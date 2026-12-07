# Agentic test environment

An AI agent (Claude Code) **provisions a test environment, prepares masked test data,
starts virtual services and runs smoke tests**. It does this under guardrails, approval
gates and an audit trail.

It is a small, complete example of Test Environment and Test Data Management practice:
- environment as code, with health checks that prove each service really answers;
- a masked golden copy with "Test Data as a Service" (reset, clone, reserve);
- virtual services generated from the same data as the database;
- one-command testing, with mutation checks to show the tests catch real faults;
- an agent that can run all of it but cannot do damage.

All data is synthetic. No real personal data is used anywhere.

| | |
|---|---|
| Design | [docs/DESIGN.md](docs/DESIGN.md) |
| Agent runbook | [docs/RUNBOOK.md](docs/RUNBOOK.md) |
| Decisions, mutation checks, AI mistakes caught | [REVIEW.md](REVIEW.md) |
| Example agent run | [reports/EXAMPLE-run-env-20261207-152913.md](reports/EXAMPLE-run-env-20261207-152913.md) |

## Architecture

```
 Claude Code  env-agent ─────────────┐   guardrails: settings.json allow/ask/deny
 (follows docs/RUNBOOK.md)           │               guard.py (PreToolUse, fails closed)
                                     │               audit.py → logs/audit.log
                     bash / curl / mvn
                                     ▼
 ┌───────────────────────── docker compose ─────────────────────────────┐
 │                                                                      │
 │  bank-api :8080  (Spring Boot 3, Java 17)                            │
 │   /accounts, /loans ............ business API                        │
 │   /tdaas/reset|clone|reserve|release  (only if TDAAS_ENABLED=true)   │
 │        │ JDBC                       │ HTTP  CREDIT_CHECK_BASE_URL    │
 │        ▼                            ▼                                │
 │  postgres:16 :5433             wiremock :8081 ◀── mappings generated │
 │   source  fake "production"      credit-check     from the database  │
 │   golden  masked snapshot        stub                                │
 │   app     working copy                                               │
 │   tdm     reservations, credit scenarios                             │
 └──────────────────────────────────────────────────────────────────────┘
   env-tests (JUnit 5, REST Assured, JDBC): black-box tests of the running environment
```

## Run it

Needs Docker, Java 17, Maven and Python 3, with bash (Git Bash on Windows). Run from
the repo root.

```bash
bash scripts/run-all.sh                    # everything: ~50 s once images are built
bash scripts/run-all.sh --non-destructive  # skip the tests that reset shared data
```

`run-all.sh` runs these steps:
1. start the stack and wait for health,
2. health check,
3. clone and reserve fresh customers for this run and generate stubs,
4. smoke, SQL-check and data-layer tests,
5. release the reservations,
6. reset tests,
7. summary.

It exits non-zero if any step fails. Other useful commands are in [CLAUDE.md](CLAUDE.md).

Ports: bank-api 8080, WireMock 8081, Postgres 5433.

## Test data orchestration

```
source (fake prod: SSN area 666, never issued)
   │  deterministic HMAC masking: SSN → 900-989, names/addresses from disjoint word lists
   ▼
golden (masked snapshot) ──restore──▶ app (working copy)       first init and POST /tdaas/reset
                                       │
          POST /tdaas/clone ───────────┤  copy a template customer under a new SSN (990-999);
                                       │  every foreign key rewritten through old→new ID maps
          POST /tdaas/reserve|release ─┘  each test run gets its own customers
                                       │
tdm.credit_scenarios ──export──▶ stubs/credit-scenarios.csv ──▶ WireMock mappings
                                       (ssn, decision, delayMs)     (one per SSN)
```

- **Deterministic masking:** the same input and key always give the same output. That's
  why the credit-bureau extract, keyed by SSN, still joins after masking. HMAC with a
  key (not a plain hash) keeps SSNs from being recovered by brute force. A check proves
  no source value remains.
- **Reset** takes a lock: a second reset at the same time gets 409. It deletes children
  first and inserts parents first, in one transaction.
- **Clone** runs in one transaction and returns the new SSN and an old→new ID map.
- **Reserve** makes concurrent runs take turns, and a primary key guarantees no
  customer is reserved twice. Reservations expire.
- **The stub always matches the database:** the CSV is exported after clone and
  reserve, mappings are generated from it, and a test compares every row with the live
  stub. An unknown SSN gets 404, never a silent approval.

## Tests

| Group | Tests |
|---|---|
| Smoke (REST Assured) | withdrawal; loan approved; loan declined; credit-check timeout → 504 with nothing written; duplicate withdrawal → 409 |
| SQL checks (`db/checks/*.sql`, each must return 0 rows) | balance = transaction history; every APPROVED loan has exactly one matching LOAN_CREDIT; no orphan or mismatched rows; no duplicate withdrawals within 60 s; no unmasked values |
| Data layer | clone keeps referential integrity and points at the new customer; clone SSNs unique; masking deterministic; parallel runs never share a customer; CSV = database = live stub |
| Destructive | reset restores the exact golden copy; reset refused while the lock is held |

Mutation checks are in REVIEW.md: a wrong loan-credit amount, a clone that keeps the
template's customer, and a missing reset lock. Each was caught by exactly the expected
tests.

## How the agent works

`env-agent` ([.claude/agents/env-agent.md](.claude/agents/env-agent.md)) is an operator,
not a developer. It follows [docs/RUNBOOK.md](docs/RUNBOOK.md):

provision → health → golden check / reset → clone + reserve → stubs → tests → release → report → (teardown)

- It runs commands exactly as written, uses read-only SQL only, and writes only under
  `reports/`.
- It classifies each failure as a test bug, an environment problem or app behaviour.
- It never works around a block.

Example: in the recorded run, the agent was told to reset "because of leftover data". It
checked first, found none, and skipped the approval-gated reset with a note.

## Guardrails

| Layer | What it does |
|---|---|
| Permission rules (`.claude/settings.json`) | **Allow:** the routine runbook commands. **Ask:** reset, golden rebuild, destructive tests, `docker compose down`. **Deny:** volume deletion, `rm -rf`. Writes outside the project are blocked. |
| Guard hook (`.claude/hooks/guard.py`) | Blocks every spelling of `docker compose down -v`, `rm -r -f` and PowerShell recursive delete, SQL DROP/TRUNCATE, writes outside the project, and agent writes outside `reports/`. It **fails closed**. Covered by 29 test cases (`test_guard.py`). |
| Database roles | The agent's SQL runs as `agent_ro`: read-only, with no access to the unmasked `source` schema. The app user can't read `source` or `golden` either. |
| App switch | The TDaaS endpoints exist only where `TDAAS_ENABLED=true`. |
| Audit (`logs/audit.log`) | Every attempt, approval request and outcome (ok, or FAILED with exit code), tagged with the agent's name. `python scripts/audit-tail.py` shows it. |

Each layer can be fooled on its own: text matching, for example, can't see through shell
variables. That's why there are several layers.

## Virtual services: WireMock and IBM RIT

This version uses **WireMock only**. The handoff for IBM DevOps Test Integrations and
APIs (RIT) is prepared but **has not been run against RIT**:
- [contracts/credit-check.openapi.yaml](contracts/credit-check.openapi.yaml), the
  contract to synchronise into RIT;
- `stubs/credit-scenarios.csv`, the same data the WireMock mappings use, which can be
  the source for a data-driven RIT stub;
- the switch is configuration only:
  `CREDIT_CHECK_BASE_URL=http://host.docker.internal:8089 docker compose up -d --force-recreate bank-api`;
- `python scripts/verify-stubs.py --url http://localhost:8089` checks any stub against
  the CSV, and the `rit` test tag runs the three loan tests.

Why both tools:
- **RIT suits design, recording and demos:** contract import, recording real traffic,
  and visual stub logic for testers.
- **WireMock suits unattended and CI runs:** it starts in seconds, needs no licence, and
  its mappings are generated from the database on every run.

The RIT evaluation's limits came from the project owner and weren't verified here:
- desktop stubs run for 5 minutes, at 1 TPS;
- there's no agent;
- the Docker image needs a licence server.

## Limitations

- **Single machine, local only.** There's no cloud, Kubernetes or multi-environment
  booking.
- **Masking has known limits.**
  - Names are masked value by value, so name frequencies survive. With small word
    lists, that is weaker than per-person masking.
  - Postcode and date of birth are masked but not checked against source, since they
    can match by chance.
  - The demo masking key is a fixed value in the compose file. A real setup would use a
    secrets vault.
- **The guardrails match text.** Shell variables or `eval` can get past the hook and
  the Bash rules; the database roles and approval rules are the backstop. The guard can
  also block harmless text: it blocked a commit message that mentioned "psql" and
  "TRUNCATE".
- **Headless agent runs need a trusted folder.** Until a human trusts the folder in the
  Claude Code CLI, the project's allow rules are ignored, so a headless run can do
  nothing (observed). A trusted headless run that reaches an approval gate hasn't been
  observed yet.
- **The 60-second duplicate-withdrawal rule is a simplification** (REVIEW.md D-01). A real
  system would use idempotency keys.
- **Not yet explained:** with Postgres down, `GET /accounts/{id}` returns a generic 500
  instead of a clear error code. And `docker compose up` once recreated two containers
  for no known reason (the data was kept).
- **CI runs the same `run-all.sh` on GitHub's Linux runners.** See the Actions tab for
  its latest result.
