# Agentic Test Environment — Design (Phase 1)

Status: APPROVED with changes (2026-11-28). See §14 for the decision log.

## 1. Purpose

A local, reproducible test environment that an AI agent (Claude Code) can provision,
seed with masked test data, wire to virtual services and smoke-test — under guardrails,
approval gates and an audit trail. It demonstrates Test Environment & Test Data
Management practices on a small banking API.

## 2. Architecture

```
                         ┌───────────────────────────────────────────────┐
  Claude Code            │ docker compose (network: testenv)             │
  env-agent              │                                               │
  ─────────────          │  ┌──────────────┐  JDBC   ┌─────────────────┐ │
  .claude/settings.json  │  │  bank-api    │────────▶│  postgres:16    │ │
   allow / ask / deny    │  │  :8080       │         │  :5432 (host    │ │
  PreToolUse guard hook  │  │  /accounts   │         │   5433)         │ │
  PostToolUse audit hook │  │  /loans      │         │  source  (fake  │ │
        │                │  │  /tdaas/*    │         │   "prod")       │ │
        │ bash / curl    │  │  /actuator   │         │  golden  (masked│ │
        ▼                │  └──────┬───────┘         │   snapshot)     │ │
  scripts/*.sh ─────────▶│         │ HTTP            │  app     (work- │ │
  mvn (env-tests)        │         │ CREDIT_CHECK_   │   ing copy)     │ │
        │                │         │ BASE_URL        │  tdm (reserv-   │ │
        ▼                │         ▼                 │   ations, scen- │ │
  logs/audit.log         │  ┌──────────────┐         │   arios)        │ │
  reports/run-*.md       │  │  wiremock    │         └─────────────────┘ │
                         │  │  :8080 (host │                             │
                         │  │   8081)      │◀── mappings generated from  │
                         │  └──────────────┘    stubs/credit-scenarios.csv│
                         └─────────┼─────────────────────────────────────┘
                                   │ alternative target (Phase 6)
                                   ▼
                         IBM RIT stub on host :8089
                         (bank-api uses http://host.docker.internal:8089)
```

Components:

| Component | Tech | Role |
|---|---|---|
| bank-api | Spring Boot 3, Java 17, JdbcTemplate, Actuator | Business API + TDaaS endpoints |
| postgres | postgres:16, plain SQL init scripts | All data, 4 schemas |
| wiremock | wiremock/wiremock:3.x | Always-on credit-check stub |
| env-tests | Maven module, JUnit 5, REST Assured, JDBC | Black-box tests against the running env |
| scripts | bash (runs in Git Bash and Linux CI), 2 small Python scripts | Generate stubs, run all, audit/guard hooks |
| .claude | agent definition, settings.json, hooks | Agent layer |

Repository layout (planned):

```
bank-api/            Spring Boot app + Dockerfile
env-tests/           API smoke, SQL checks, data-layer tests
db/init/             01_schemas.sql, 02_source_data.sql, 03_masking.sql, 04_roles.sql
db/checks/           one .sql file per validation check (must return 0 rows)
stubs/               credit-scenarios.csv (generated), wiremock/mappings (generated + static)
contracts/           credit-check.openapi.yaml (for RIT)
scripts/             up.sh, health.sh, gen-stubs.py, run-all.sh, sql-ro.sh
.claude/             agents/env-agent.md, settings.json, hooks/audit.py, hooks/guard.py
docs/                DESIGN.md, RUNBOOK.md
logs/ reports/       audit.log, run reports (git-ignored except examples)
docker-compose.yml  pom.xml (parent)  README.md  REVIEW.md
```

Why black-box env-tests in a separate module: they test the *environment*
(containers, data, stubs) as a deployed system, not the app in isolation. They need nothing
but URLs and a JDBC connection, so they can run against any environment.

## 3. Data model

### 3.1 Schemas

| Schema | Contents | Who can read |
|---|---|---|
| `source` | Fake "production" data, unmasked-looking | `tdm_owner` only (never the agent, never bank-api) |
| `golden` | Masked snapshot built from `source`; same tables as `app` | `tdm_owner`, `bank_app` (for reset), `agent_ro` |
| `app` | Working data used by bank-api and tests | `bank_app` (rw), `agent_ro` (read) |
| `tdm` | `reservations`, `credit_scenarios`, `clone_ssn_seq` | `bank_app` (rw), `agent_ro` (read) |

Four schemas instead of the two in the brief (approved, Q1). `golden` gives reset a
fixed copy to restore from. `tdm` keeps the TDaaS control tables out of the business schema.

### 3.2 `app` tables (identical shape in `golden` and in `source`)

```sql
customers    (customer_id BIGINT PK, ssn CHAR(11) UNIQUE NOT NULL,
              first_name, last_name, address_line, city, postcode, date_of_birth)
accounts     (account_id BIGINT PK, customer_id FK→customers,
              account_type CHECK IN ('CHECKING','SAVINGS'),
              balance NUMERIC(12,2) CHECK (balance >= 0))
loans        (loan_id BIGINT PK, customer_id FK→customers, account_id FK→accounts,
              amount NUMERIC(12,2) > 0, term_months INT,
              status CHECK IN ('APPROVED','DECLINED'), credit_reference, created_at)
transactions (txn_id BIGINT PK, account_id FK→accounts, loan_id FK→loans NULL,
              txn_type CHECK IN ('DEPOSIT','WITHDRAWAL','LOAN_CREDIT'),
              amount NUMERIC(12,2) > 0, created_at,
              CHECK ((txn_type = 'LOAN_CREDIT') = (loan_id IS NOT NULL)))
```

- IDs come from sequences (`GENERATED BY DEFAULT AS IDENTITY`), so reset can keep golden IDs
  and set the sequences past them.
- `loans` stores `customer_id` and `account_id` on purpose. Both have to be remapped
  correctly on clone, which gives the "clone keeps the template's customer ID" mutation
  something real to catch.
- Invariant: `balance = Σ DEPOSIT + Σ LOAN_CREDIT − Σ WITHDRAWAL`. Source data
  is generated so that every account starts with an opening DEPOSIT.

### 3.3 `source` extras

`source.credit_profiles (ssn PK, score INT, scenario CHECK IN ('APPROVE','DECLINE','TIMEOUT'))`
is keyed by **SSN, not customer_id**. It stands in for a credit-bureau extract. It shows
why masking has to be deterministic: after masking, `credit_profiles.ssn` must still join
to `customers.ssn`.

### 3.4 `tdm` tables

```sql
tdm.reservations     (customer_id PK FK→app.customers, run_id TEXT NOT NULL,
                      reserved_at, expires_at)        -- PK = a customer can't be reserved twice
tdm.credit_scenarios (ssn PK, decision TEXT, delay_ms INT) -- source of truth for stubs
tdm.clone_ssn_seq    -- sequence for clone SSNs
```

### 3.5 Source data (synthetic)

- Generated by plain SQL (`generate_series` with `setseed`), so it is reproducible.
  About 200 customers, 350 accounts, 60 loans, 1,500 transactions.
- **SSNs use area 666** (`666-GG-SSSS`). The SSA never issues area 666, so the values
  look real but can't belong to anyone. Masked SSNs use 900–999, so the two ranges
  can't overlap.
- Names and streets come from list A. Masked values come from list B, and the two lists
  share no entries. That's what lets the "no source values remain" check be exact.
- Cities are fictional.

## 4. Masking rules (golden copy build)

The masking runs in plain SQL (`db/init/03_masking.sql`, re-runnable via `scripts/build-golden.sh`).
It uses `pgcrypto` `hmac(value, MASK_KEY, 'sha256')`. HMAC with a key, not a plain
hash, because there are only about 10⁹ possible SSNs and a plain hash could be reversed
by trying them all.

| Field | Rule | Deterministic? | Notes |
|---|---|---|---|
| ssn | `9AA-GG-SSSS`: area = 900 + h mod 90 (900–989), group 01–99, serial 0001–9999 | Yes | 990–999 reserved for clones, so they never collide; UNIQUE constraint fails the build loudly on a collision |
| first_name / last_name | list B[h mod len] | Yes | Same source name → same masked name everywhere |
| address_line | (h mod 9000 + 100) ‖ ' ' ‖ streetB[h mod len] | Yes | |
| city / postcode | list B lookup / derived from h | Yes | |
| date_of_birth | shift by (h mod 181) − 90 days | Yes | Age bands roughly preserved |
| ids, balances, amounts, dates, status | kept | n/a | Not PII; needed for realistic tests |
| credit_profiles.ssn | same SSN function | Yes | So it still joins to customers |

The build copies `source` → `golden` with masking applied. It then derives
`golden.credit_scenarios` from the masked credit profiles (APPROVE → APPROVED / 0 ms,
DECLINE → DECLINED / 0 ms, TIMEOUT → APPROVED / 5000 ms).

Masking verification (`db/checks/c5_no_unmasked_values.sql`, run as `tdm_owner`): zero rows
where any `golden`/`app` SSN, first+last name, or address equals a value in `source`, and
zero SSNs outside `9\d\d-\d\d-\d\d\d\d`.

## 5. TDaaS design (bank-api, `/tdaas/*`)

Enabled only when `TDAAS_ENABLED=true` (set in the local compose file only). Otherwise
the endpoints return 404.

### 5.1 `POST /tdaas/reset`

The restore logic exists **once**, as the plain-SQL function `tdm.restore_app_from_golden()`.
It is called by:
- **first init** (`db/init/05_load_app.sql`), so `app` is populated as soon as the
  container is healthy (see §14, decision 1);
- **`POST /tdaas/reset`** on later runs.

Reset endpoint:
1. `BEGIN`; `pg_try_advisory_xact_lock(RESET_LOCK)`. If it fails → **409 RESET_IN_PROGRESS**
   (no waiting, no queueing).
2. `SELECT tdm.restore_app_from_golden()`, which does three things:
   - Deletes children first: `transactions → loans → accounts → customers`, plus
     `tdm.reservations` and `tdm.credit_scenarios`.
   - Inserts parents first: `customers → accounts → loans → transactions` from `golden`,
     then `credit_scenarios`.
   - Runs `setval` on each identity sequence to its max ID and restarts `clone_ssn_seq`.
3. `COMMIT`. Returns the row counts for each table.

Clone and reserve take the same lock in **shared** mode (`pg_advisory_xact_lock_shared`),
so a reset can't run halfway through a clone.

### 5.2 `POST /tdaas/clone` `{ "templateCustomerId": 17 }`

One transaction. Plain SQL with temporary **ID map tables** (`ON COMMIT DROP`):

```
new SSN  = '99' || d || '-' || ... from nextval(tdm.clone_ssn_seq)   (area 990–999)
customer : INSERT ... RETURNING customer_id                → new_customer_id
map_acct : SELECT account_id AS old_id, nextval(acct_seq) AS new_id FROM app.accounts
           WHERE customer_id = :template
           INSERT INTO app.accounts SELECT m.new_id, :new_customer_id, ... JOIN map_acct m
map_loan : same pattern; loans.customer_id := new, loans.account_id := map_acct.new_id
txns     : INSERT ... account_id := map_acct.new_id, loan_id := map_loan.new_id (LEFT JOIN)
scenario : INSERT INTO tdm.credit_scenarios (new SSN, template's decision, delay)
```

IDs are pre-allocated with `nextval` into the map. That avoids Postgres's limit that
`INSERT … SELECT … RETURNING` can't return the source row's old ID. Every foreign key is
then rewritten with a JOIN through a map, never copied as-is.

Response: `{ ssn, customerId, accountIds: {old: new}, loanIds: {old: new}, transactionCount }`.

### 5.3 `POST /tdaas/reserve` `{ runId, count }` or `{ runId, customerIds: [...] }`, and `POST /tdaas/release` `{ runId }`

- Reserve by count: reservers take turns on a reserve-only advisory lock. Each one
  then inserts the first `:n` customers without a reservation. The PK on
  `reservations.customer_id` is the final guarantee against double booking.
  *(Originally `FOR UPDATE SKIP LOCKED`. That returned 0 customers under contention,
  found by test D5; see REVIEW.md mistake 5.)*
- Reserve by IDs (used for fresh clones): a PK conflict → 409.
- Reservations expire after `expires_at` (default 30 min), so a crashed run can't hold
  customers forever.
- Release deletes the run's rows and returns how many it removed.

## 6. bank-api business endpoints

| Endpoint | Success | Errors |
|---|---|---|
| `GET /accounts/{id}` | 200 account + balance | 404 ACCOUNT_NOT_FOUND |
| `POST /accounts/{id}/withdrawals {amount}` | 201 {transactionId, balance} | 422 INSUFFICIENT_FUNDS, 409 DUPLICATE_WITHDRAWAL (same account + amount within 60 s, checked under `SELECT … FOR UPDATE` on the account; a *business decision*, see REVIEW.md) |
| `POST /loans {accountId, amount, termMonths}` | 201 {loanId, status: APPROVED, balance} | 422 LOAN_DECLINED, 504 CREDIT_CHECK_TIMEOUT, 502 CREDIT_CHECK_UNAVAILABLE |

Loan flow. **The credit check is called before any DB transaction opens**, so a slow
downstream never holds DB locks:

1. Look up the account and the customer's SSN (read only).
2. Call `POST {CREDIT_CHECK_BASE_URL}/credit-checks {ssn, amount}`. Uses
   `CREDIT_CHECK_TIMEOUT_MS` (default 2000) for both connect and read timeouts.
3. Timeout → 504, **nothing written**. Connection error or non-2xx → 502, nothing written.
4. DECLINED → one insert of a `loans` row with status DECLINED (a complete record, no
   balance change) → 422. *(Approved, Q2.)*
5. APPROVED → one `@Transactional` block: insert loan APPROVED, update balance, insert
   LOAN_CREDIT txn with `loan_id`. Any failure rolls back all three.

Credit-check contract (`contracts/credit-check.openapi.yaml`):
`POST /credit-checks` request `{ssn, amount}` → 200 `{ssn, decision: APPROVED|DECLINED, score, reference}`.

## 7. Virtual services and stub data flow

```
source.credit_profiles ──mask──▶ golden.credit_scenarios ──reset──▶ tdm.credit_scenarios
                                                            clone adds rows ─┘
tdm.credit_scenarios ──scripts/export-scenarios.sh (psql \copy)──▶ stubs/credit-scenarios.csv
                                                                     (ssn,decision,delayMs)
        ┌───────────────────────────────┴─────────────────────────┐
        ▼                                                         ▼
scripts/gen-stubs.py → stubs/wiremock/mappings/*.json       YOU: RIT data-driven stub
  one mapping per SSN: matchesJsonPath $.ssn == X           (same CSV as data source,
  fixedDelayMilliseconds = delayMs                           OpenAPI synced into RIT)
  then POST /__admin/mappings/reset to reload               on host :8089
```

- Fallback mapping (lowest priority): unknown SSN → **404 UNKNOWN_SSN**. A missing
  scenario fails loudly instead of quietly returning "approved".
- Static `health` mapping: `GET /health-probe` → 200 `{"status":"UP"}`. Used by the
  compose health check.
- Because the CSV is exported *after* clone and reserve, stubs always include the run's
  freshly cloned SSNs. A test (`StubMatchesDatabaseTest`) compares every CSV row with the
  live stub response.

## 8. docker-compose health checks (real, not "container started")

| Service | Health check | Proves |
|---|---|---|
| postgres | `psql -U tdm_owner -tAc "select count(*) from golden.customers"` returns > 0 | DB is up *and* the init scripts plus golden build finished |
| wiremock | `curl -fs localhost:8080/health-probe` returns `"UP"` | Mappings loaded and answering |
| bank-api | `curl -fs localhost:8080/actuator/health` returns `"UP"` (includes the DB health indicator) | App started and can query Postgres |

`depends_on: condition: service_healthy` orders startup. `scripts/health.sh` re-checks all
three from the host, plus a real `GET /accounts/1`. That works on a fresh start because
first init already loads `app` from `golden` (§5.1). Phase 2 will confirm `curl` exists in
each image; if not, I'll fall back to `wget` or a Java-free alternative and say so.

Host ports: bank-api 8080, wiremock **8081**, postgres **5433** (5432 is in use on your
machine). 8089 is left free for RIT.

## 9. Tests

`scripts/run-all.sh` = compose up --wait → health → reset → clone and reserve → export and
generate stubs → `mvn -pl env-tests verify` → SQL checks → release → summary.
JUnit tags: `smoke`, `sqlcheck`, `datalayer`. `datalayer` includes reset, so it's
destructive (see §10).

| ID | Type | Test | Pass condition |
|---|---|---|---|
| S1 | smoke | Withdrawal on a reserved, cloned account | 201; balance −amount; one WITHDRAWAL txn |
| S2 | smoke | Loan approved | 201; balance +amount; APPROVED loan + LOAN_CREDIT of equal amount |
| S3 | smoke | Loan declined | 422 LOAN_DECLINED; balance unchanged; no LOAN_CREDIT |
| S4 | smoke | Credit-check timeout | 504 CREDIT_CHECK_TIMEOUT within ~client timeout; no loan row, balance unchanged |
| S5 | smoke | Duplicate withdrawal within 60 s | second call 409 |
| C1 | sqlcheck | balance = Σ transactions per account | 0 rows |
| C2 | sqlcheck | every APPROVED loan has exactly one LOAN_CREDIT, same amount | 0 rows |
| C3 | sqlcheck | no orphans (FK-less paths: reservations, scenarios without customers; loan.customer ≠ account.customer) | 0 rows |
| C4 | sqlcheck | no two WITHDRAWALs same account + amount within 60 s | 0 rows |
| C5 | sqlcheck | no unmasked values in app/golden, all SSNs 9xx | 0 rows |
| D1 | datalayer | clone keeps referential integrity; cloned loans/accounts point to NEW customer; no row references template IDs | asserts |
| D2 | datalayer | 20 clones → 20 unique SSNs, all in 990–999 | asserts |
| D3 | **destructive** | reset after dirtying data → counts equal golden counts exactly, and no row differs from golden | asserts |
| D4 | datalayer | masking deterministic: `mask_ssn(x)` twice is equal; recomputing every field from source equals stored golden; another key gives another result | asserts |
| D5 | datalayer | 2 parallel runs × 10 threads reserving at the same instant → all 201, disjoint sets | asserts |
| D6 | **destructive** | reset refused (409) while another TDaaS operation holds the lock, 200 after release. *(Was "exactly one 200 of N concurrent resets", which is wrong; see REVIEW.md mistake 6)* | asserts |
| D7 | datalayer | every CSV row = `tdm.credit_scenarios` = live stub answer (incl. delay) | asserts |

Phase 4 as built: the tags are `smoke`, `sqlcheck`, `datalayer` (non-destructive) and
`destructive` (D3, D6). See REVIEW.md D-04.

Planned mutation checks (Phase 4): (a) LOAN_CREDIT amount = amount × 1.1 → S2, C2, C1
should fail; (b) clone copies `loans.customer_id` from the template → D1, C3 should fail;
(c, optional, if time allows) remove the reset lock → D6 should fail.

## 10. Agent layer

### 10.1 Agent: `.claude/agents/env-agent.md`
Purpose-scoped system prompt: follow `docs/RUNBOOK.md` step by step, never improvise
destructive commands, stop and report on the first failed gate, and write
`reports/run-<runId>.md`. Tools: Bash, Read, Grep, Glob, plus Write limited by hook to `reports/`.

### 10.2 Guardrails, in layers (one layer alone is not enough)

| Layer | What it does |
|---|---|
| 1. `settings.json` permissions | **allow**: `docker compose up/ps/logs`, `scripts/health.sh`, `scripts/run-all.sh --non-destructive`, `mvn … -Dgroups=smoke,sqlcheck`, `scripts/sql-ro.sh`, curl to `localhost:8080/tdaas/clone|reserve|release`, `scripts/gen-stubs.py`. **ask**: `docker compose down`, curl `…/tdaas/reset`, `scripts/build-golden.sh`, `mvn … datalayer`, full `run-all.sh`. **deny**: `docker volume rm/prune`, `docker compose down -v / --volumes`, `docker system prune`, `rm -rf`, edits outside the project |
| 2. PreToolUse guard hook (`guard.py`) | Prefix rules can be bypassed (`down --remove-orphans -v`), so a regex hook blocks `-v`/`--volumes`, `volume rm/prune`, `DROP`/`TRUNCATE`, and any Write/Edit path outside the project root. It exits with code 2, so the block reaches the agent |
| 3. Database roles | The agent's SQL goes through `scripts/sql-ro.sh` as `agent_ro`: `SELECT` on app/golden/tdm only, **no access to `source`**. Even a bypassed prompt can't write or read unmasked data |
| 4. App guard | TDaaS only when `TDAAS_ENABLED=true`; reset lock |
| 5. Audit | PreToolUse logs every attempt (including blocked ones); PostToolUse logs every result → `logs/audit.log` (JSON lines: ts, session, agent, tool, command, decision, exit) |

I'll confirm the exact permission-rule syntax and hook ordering against Claude Code's
docs in Phase 5, and show proof rather than assume it.

### 10.3 Runbook (`docs/RUNBOOK.md`)

```
0. runId = env-<yyyyMMdd-HHmmss>
1. Provision        docker compose up -d --wait                     (allow)
                    (fresh volume: init builds golden AND loads app from it)
2. Health check     scripts/health.sh — all 3 + GET /accounts/1      (allow)  STOP on failure
3. Golden copy      if golden missing → build-golden.sh             (ASK – approval gate)
                    if a later run needs a clean app → POST /tdaas/reset (ASK – approval gate)
4. Data for run     POST /tdaas/clone ×3 (approve/decline/timeout templates)
                    POST /tdaas/reserve {runId, customerIds}        (allow)
5. Stubs            export-scenarios.sh → gen-stubs.py → reload WireMock → verify one mapping
6. Tests            mvn verify -Dgroups=smoke,sqlcheck -DrunId=...  (allow)
7. Release          POST /tdaas/release {runId}                      (allow; also on failure)
8. Report           reports/run-<runId>.md: steps, timings, results, failures classified
                    (test bug / environment / app behaviour), audit-log excerpt
9. Teardown         only if asked: docker compose down              (ASK – approval gate)
```

## 11. RIT handoff (Phase 6)

- Switch: `CREDIT_CHECK_BASE_URL=http://host.docker.internal:8089` (via `.env` or an
  inline variable), then `docker compose up -d --force-recreate bank-api`. No code change.
- You build the stub in RIT 11.0.1 from `contracts/credit-check.openapi.yaml`, using
  `stubs/credit-scenarios.csv` as the data source. Export the CSV **after** step 4 of
  the runbook, so the cloned SSNs are in it.
- Desktop stub limits: **5 minutes of runtime and 1 TPS**. So, against RIT:
  - Run **only S2, S3, S4**, one at a time (`-Dgroups=rit`, sequential, about 2 s pause
    between calls). No parallel tests and no D-tests.
  - Preparation (clone, reserve, CSV export) happens *first*, with the stub still off.
  - I then ask you to start the stub, and run the three tests as soon as you confirm.
    They should finish well within 5 minutes; S4 takes about 2 s.
  - Then I switch bank-api back to WireMock.
- Reasons for the split (per your notes, which I can't verify independently): RIT for
  design, recording and demos; WireMock for unattended runs and CI. The RIT evaluation
  stub runs for only 5 minutes from the desktop, has no agent, and its Docker image
  needs a licence server.

## 12. Assumptions

1. US-style SSNs (`AAA-GG-SSSS`), USD amounts, NUMERIC(12,2).
2. Single-currency; no interest calculation; loan = immediate credit of principal.
3. Client timeout 2000 ms, timeout scenario delay 5000 ms.
4. Scripts are bash, so they run in Git Bash on your Windows machine and on Linux CI.
   Python (stdlib only) is used for two small scripts: stub generation and the hooks,
   because jq isn't installed and parsing JSON in bash is fragile. Verified that `python`
   runs in Git Bash (3.14.3). Scripts call `python`, not `python3`: on this machine
   `python3` is the Windows Store alias stub.
5. `psql` runs inside the postgres container (`docker compose exec`); nothing to install.
6. The masking key is a fake demo value in `.env.example`; real use would read it from a vault.
7. CI: a small GitHub Actions workflow (WireMock only): compose up → `run-all.sh`
   → upload the report. Added in Phase 6.

## 13. Answers to Phase 1 questions

- **Q1** 4 schemas: yes.
- **Q2** Declined loan: keep the DECLINED loan row.
- **Q3** Repo: `agentic-test-env`, public, under Akash5993.
- **Q4** RIT 11.0.1 on this same machine; bank-api uses `host.docker.internal:8089`.
- **Q5** Yes, a small GitHub Actions workflow, WireMock only.

## 14. Decision log (Phase 1 review)

1. **Fresh-start ordering bug (runbook step 2 vs 3).** Chosen: **load `app` from `golden`
   during first init**, not "move the account check after reset". Reasons:
   - The environment is usable the moment `compose up --wait` returns. That's what a
     tester or CI job expects from "provisioned".
   - The health check can stay a real end-to-end probe (API → DB → data) on every start.
   - Reset stays a deliberate, approval-gated action for *later* runs. If the first
     start needed a reset, every fresh provision would hit an approval gate.
   - Init and reset call the same SQL function (`tdm.restore_app_from_golden()`), so
     there's one copy of the logic and no drift.
2. **RIT runs**: only S2–S4, one at a time, with the stub started just before (§11).
3. **60-second duplicate-withdrawal rule** is recorded in REVIEW.md as a business decision.
4. **Thin slices**; time spent is reported for each phase. D6 and mutation (c) are optional.

## 15. Time log

| Phase | Start | End | Elapsed |
|---|---|---|---|
| 1 Design (incl. review update) | 17:40 | 17:53 | ~13 min |
| 2 Environment as code | 17:53 | 18:04 | ~11 min (first image build 1 m 41 s; fresh start from empty volume 19.5 s) |

| 3 Test data orchestration | 14:36 | 14:47 | ~11 min |
| 4 Tests (incl. 3 mutation checks) | 14:49 | 15:10 | ~21 min (full `run-all.sh`: 48 s) |
| 5 Agent layer | 15:19 | 15:34 | ~15 min (agent runbook run: 65 s) |
| 6 README, CI, publish (RIT run dropped by owner) | 15:39 | 15:44 | ~5 min (first CI run green: 17/17 tests, 1 m 50 s) |

Phase 6 change: the owner decided on **WireMock only**. The RIT run (§11) was not done. The
handoff (OpenAPI spec, CSV, `rit` tag) stays in the repo, unexecuted against RIT.

Phase 3 changes from the design:
- **Clone SSNs are built in Java** (`TdaasService.nextCloneSsn`) from
  `tdm.clone_ssn_seq`, not by a SQL function. That avoids an init change, which would
  need the volume recreated.
- **409 RESET_IN_PROGRESS also covers "a clone or reservation is running"**, because
  they share one advisory lock.
- **Reserve by count is all-or-nothing.** If fewer customers are free than requested,
  for example in a rare race with another run, it rolls back with 409
  NOT_ENOUGH_FREE_CUSTOMERS so the caller can retry.
- **The CSV and generated mappings are git-ignored.** They're regenerated on every run.
- **The OpenAPI spec is 3.0.3,** the safer choice for importing into RIT 11.

Note: the masking SQL (`db/sql/build_golden.sql`) moved into Phase 2. Decision 1 means
first init must build golden and load app. Phase 3 adds the TDaaS endpoints and the
evidence for masking.
