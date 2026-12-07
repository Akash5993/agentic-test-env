# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

A portfolio project: an AI-agent-operated test environment. An agent:
- provisions `bank-api` + Postgres + WireMock,
- builds and serves masked test data ("Test Data as a Service"),
- starts virtual services,
- runs smoke tests,

all under guardrails, approval gates and an audit trail. The full design is in
`docs/DESIGN.md`; decisions, mutation checks and AI mistakes are in `REVIEW.md`.

## Rules

1. **Work in phases** (DESIGN.md §PHASES: 1 design, 2 environment, 3 data orchestration,
   4 tests, 5 agent layer, 6 RIT switch/README/publish). Build each phase in thin slices.
   Record the time spent in DESIGN.md §15.
2. **Plan before coding, then wait for approval.** At the start of a phase, describe what
   you'll build. At the end, show the evidence (real command output) and stop until the
   user approves.
3. **Commit at the end of each phase**, after approval. The repo isn't initialised yet:
   the first commit creates it, and GitHub (`Akash5993/agentic-test-env`, public) is set
   up in Phase 6.
4. **Only use masked data.** Work with `golden`, `app` and `tdm`. The `source` schema
   (fake "production" data) is read only by the masking build and the masking check, as
   `tdm_owner`. Never copy `source` values into tests, stubs, logs or docs. Generate new
   data synthetically, never from real PII.
5. **Never run destructive commands:**
   - `docker compose down -v`/`--volumes`
   - `docker volume rm/prune`
   - `docker system prune`
   - `rm -rf`
   - SQL `DROP`/`TRUNCATE`

   If one is needed, ask the user to run it. The hooks in `.claude/` enforce this (see
   below); don't work around a block.
6. Never claim something works without running it and showing the output. Never invent
   results; say when something couldn't be verified. Keep code simple and readable: the
   user reviews every file.

## Build, run and test

Run in Git Bash. Use `python`, not `python3`: on this machine `python3` is the
Windows Store stub.

```bash
docker compose up -d --build --wait      # build bank-api image, start all 3 services, wait for health
bash scripts/health.sh                   # host-side checks incl. GET /accounts/1; exit code = failures
docker compose up -d --build bank-api    # rebuild/restart the app after Java changes
mvn -f bank-api/pom.xml -q package       # local compile (the Dockerfile also builds inside Docker)
docker compose logs bank-api             # startup log shows "Credit check target: <url>"
docker compose down                      # stop (keeps the data volume)

# SQL as the read-only role (no access to schema "source")
docker compose exec -T -e PGPASSWORD=agent_ro_local postgres psql -h 127.0.0.1 -U agent_ro -d bank -c "..."

curl -X POST localhost:8081/__admin/mappings/reset   # make WireMock reload mappings from stubs/wiremock

# Test data (TDaaS, local only). reset is approval-gated: it overwrites shared data
curl -X POST localhost:8080/tdaas/reset
curl -H 'Content-Type: application/json' -d '{"templateCustomerId":6}' localhost:8080/tdaas/clone
curl -H 'Content-Type: application/json' -d '{"runId":"r1","count":3}' localhost:8080/tdaas/reserve   # or "customerIds":[...]
curl -H 'Content-Type: application/json' -d '{"runId":"r1"}' localhost:8080/tdaas/release

# Stubs: DB -> CSV -> WireMock mappings -> verify every row against the live stub
bash scripts/export-scenarios.sh && python scripts/gen-stubs.py && python scripts/verify-stubs.py
python scripts/verify-stubs.py --url http://localhost:8089           # same check against the RIT stub

bash scripts/build-golden.sh             # rebuild golden from source (approval-gated; then reset)
docker compose exec -T postgres psql -U tdm_owner -d bank -f - < db/checks/c5_no_unmasked_values.sql  # must be 0 rows
```

Ports: bank-api 8080, WireMock **8081**, Postgres **5433** (5432 is taken on the dev
machine). 8089 is reserved for the user's IBM RIT stub. Switch bank-api to RIT by
setting `CREDIT_CHECK_BASE_URL=http://host.docker.internal:8089`, then
`docker compose up -d --force-recreate bank-api`.

**Tests** live in `env-tests` (JUnit 5, REST Assured, AssertJ, JDBC). They're black-box
tests against the running environment, so the stack must be up.

```bash
bash scripts/run-all.sh                      # everything, incl. destructive (resets shared data): ~50 s
bash scripts/run-all.sh --non-destructive    # skips reset tests
bash scripts/prepare-run.sh [runId]          # needed before smoke tests: clone+reserve+stubs -> target/run-data.json
mvn -pl env-tests test -Dgroups="smoke | sqlcheck | datalayer"   # by tag (JUnit 5 tag expression)
mvn -pl env-tests test -Dtest=LoanSmokeTest                      # one class
mvn -pl env-tests test -Dtest='LoanSmokeTest#s4*'                # one method
```

- **Tags:**
  - `smoke`: S1–S5.
  - `sqlcheck`: C1–C5, each a file in `db/checks/` returning violating rows. The first
    line `-- run-as: tdm_owner` picks the owner role; the default is `agent_ro`.
  - `datalayer`: D1, D2, D4, D5, D7. Adds data, never removes it.
  - `destructive`: D3, D6. Resets shared data, so it's approval-gated.
  - `rit`: S2–S4. For the RIT stub; set `RIT_PAUSE_MS` for its 1 TPS limit.
- **Run destructive tests last:** a reset removes the run's clones, so D7 and the smoke
  tests would then fail.
- **The test JVM runs in UTC** (surefire `argLine`). Postgres 16 rejects the Windows
  JVM's default `Asia/Calcutta`.
- **Every "0 rows = pass" check needs a negative control.** Mutation results are in
  REVIEW.md.

## Architecture

```
agent (Claude Code) ──bash/curl──▶ bank-api :8080 ──JDBC──▶ postgres :5433
                                      │                      source → golden → app, tdm
                                      └─HTTP CREDIT_CHECK_BASE_URL─▶ wiremock :8081
                                                                     (or IBM RIT :8089)
```

**Four Postgres schemas**:
- `source`: fake production data. SSN area 666, which is never issued; seeded with
  `setseed`, so it's reproducible.
- `golden`: the masked copy, built by `db/sql/build_golden.sql`.
- `app`: the working copy.
- `tdm`: `credit_scenarios`, `reservations`, `clone_ssn_seq`.

The bank tables (customers, accounts, loans, transactions) are defined once in
`tdm.create_bank_tables(schema)`. Change their shape there.

**Masking** (`db/init/02_functions.sql`) is deterministic HMAC with the key in session
setting `tdm.mask_key`:
- Masked SSNs use 900–989; 990–999 is reserved for clones.
- Masking word lists are disjoint from the source lists, so "no source value remains"
  is checkable exactly.
- `credit_profiles` is keyed by SSN, which is why masking must be deterministic.

**Golden restore:** `tdm.restore_app_from_golden()` is the single implementation (it
deletes children first and inserts parents first). It is used by first init
(`06_load_app.sql`) and by `POST /tdaas/reset`. Reset takes a try-advisory-lock
(409 if busy); clone and reserve take it shared.

`db/init/*` runs only on an empty volume. Changing it needs the volume recreated, which
is rule 5's job for the user.

**TDaaS (`bank-api/.../tdaas/`, only when `TDAAS_ENABLED=true`; design in DESIGN.md §5):**
- **clone** copies a template customer under a new 990–999 SSN. It pre-allocates IDs
  with `nextval` into temporary ID-map tables and rewrites every foreign key through
  those maps.
- **reserve/release**: reservers take turns on a reserve-only advisory lock
  (`RESERVE_LOCK`), with the PK on `tdm.reservations.customer_id` as the final
  guarantee. Don't switch back to `SKIP LOCKED`: under READ COMMITTED it returned 0
  customers under contention (REVIEW.md mistake 5).

**Stub data flow:** `tdm.credit_scenarios` → `stubs/credit-scenarios.csv`
(ssn, decision, delayMs). From that CSV:
- generated WireMock mappings,
- the user's data-driven RIT stub,
- `contracts/credit-check.openapi.yaml`.

Unknown SSNs hit a fallback that returns 404 UNKNOWN_SSN.

**bank-api** (Spring Boot 3.5 / Java 17, `JdbcTemplate` with plain SQL, no JPA):
- Loan flow (`LoanService`): the credit check runs **outside** any DB transaction.
  - timeout → 504 CREDIT_CHECK_TIMEOUT, nothing written
  - other failure → 502, nothing written
  - DECLINED → one DECLINED loan row, then 422
  - APPROVED → loan + balance + LOAN_CREDIT in one `TransactionTemplate`
- Timeout detection walks the whole cause chain.
- Withdrawals lock the account row and reject the same amount within 60 s. That's a
  business decision (REVIEW.md D-01).

**Roles:**
- `tdm_owner`: superuser.
- `bank_app`: rw on app/tdm; it can't read source or golden.
- `agent_ro`: SELECT on app/golden/tdm, never source.

## Agent

`env-agent` (`.claude/agents/env-agent.md`) follows `docs/RUNBOOK.md` and writes
`reports/run-<id>.md`.
- **In a session:** use it as a subagent. Approval prompts come to the human.
- **Headless:** `claude --agent env-agent -p "Run docs/RUNBOOK.md steps 0 to 8"`. The
  folder must be trusted in the CLI; otherwise every allow rule is ignored and nothing
  runs (observed). In a trusted headless run, APPROVAL steps should be refused because
  there's no human to answer. That follows from the docs but hasn't been observed here yet.

Check what happened with `python scripts/audit-tail.py 40 [--agent env-agent]` and
`python .claude/hooks/test_guard.py` (29 guard cases).

## Guardrails and hooks (`.claude/`)

- **`settings.json` permissions.** Deny volume deletion and `rm -rf`. Ask before reset,
  `build-golden.sh`, the full `run-all.sh`, destructive tests and
  `docker compose down/stop/rm`. The runbook's routine commands are on the allow list,
  so write runbook commands to match the allow rules exactly.
  `blockWritesOutsideWorkingDirectories` is on.
- **`hooks/guard.py`** (PreToolUse on Bash, PowerShell, Write, Edit, NotebookEdit).
  - Blocks any spelling of `down -v`, `rm -r -f`, PowerShell recursive delete, SQL
    DROP/TRUNCATE in psql commands, writes outside the project, and env-agent writes
    outside `reports/`.
  - Fails closed (`"onFailure": "block"`).
  - It also matches the text of *your own* commands, so a test that only mentions
    `rm -rf` gets blocked. Put such cases in `test_guard.py`.
- **`hooks/audit.py`** (PostToolUse, PostToolUseFailure, PermissionRequest) writes
  `logs/audit.log`. Each call leaves:
  - an attempt line (from guard),
  - an `approval-requested` line, if a prompt was shown,
  - an `ok` or `FAILED` outcome line.

  A request with no outcome means a human denied it.
- Known gaps (REVIEW.md D-06): the matching is text-based, so variables and `eval`
  aren't seen. The DB roles and the approval rules are the backstop.

## Conventions

- Plain SQL in files under `db/` (no ORM, no migration tool). Scripts in bash (Git Bash
  + Linux CI). Python is stdlib-only, for JSON-heavy jobs (hooks, stub generation).
- `.sh`/`.sql`/`.py`/`.json`/`.yml` stay LF (`.gitattributes`). CRLF breaks the
  Postgres init scripts.
- API errors use `ApiException(status, CODE, message)`, rendered as
  `{"error": CODE, "message": ...}`, with stable upper-snake codes.
- Health checks prove the service answers correctly (a real query or a stub response),
  not just that the container is up.
- Fake local-only passwords and mask key are defaults in `docker-compose.yml`. Override
  them via `.env` (git-ignored; see `.env.example`).
- Decisions go in REVIEW.md "Decisions". Any AI mistake found goes in "AI mistakes caught
  in review".
