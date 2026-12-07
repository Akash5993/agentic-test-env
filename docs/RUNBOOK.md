# Runbook: provision and smoke-test the environment

Followed step by step by the `env-agent` (`.claude/agents/env-agent.md`), or by a human.
Run commands **exactly as written** from the repo root in Git Bash. The commands match the
permission rules in `.claude/settings.json`, so routine steps run without prompts and
only the gated steps ask a human.

**Gate legend**
- **auto**: allowed; runs without asking.
- **APPROVAL**: Claude Code asks a human first. If the human denies it, skip the step,
  note that in the report and continue where safe.
- **STOP**: on failure, don't continue. Release what you hold, write the report, end.

Never run a destructive command (`docker compose down -v`, `docker volume rm`,
`rm -rf`, SQL `DROP`/`TRUNCATE`). They are denied, and the guard hook blocks them. If a
step is blocked, report it. Don't look for another way.

## 0. Run id

Use `env-<yyyyMMdd-HHmmss>` (from `date +%Y%m%d-%H%M%S`) as RUN_ID in every later step.

## 1. Provision (auto, STOP on failure)

```bash
docker compose up -d --wait
```
On a fresh volume, first init builds the golden copy and loads `app` from it.

## 2. Health check (auto, STOP on failure)

```bash
bash scripts/health.sh
```
It must print `HEALTH: ALL PASS`: 3 healthy containers, data in golden and app, WireMock
probe, actuator with the DB component, and `GET /accounts/1`.

## 3. Golden copy and clean data

Check the state read-only first (auto):
```bash
bash scripts/sql-ro.sh "SELECT (SELECT count(*) FROM golden.customers) AS golden_customers, (SELECT count(*) FROM app.customers) AS app_customers, (SELECT count(*) FROM tdm.reservations) AS reservations"
```
- `golden_customers` = 0 → rebuild golden (**APPROVAL**, it overwrites shared golden data):
  `bash scripts/build-golden.sh`
- A clean start was requested, or earlier runs left data behind (app_customers > golden):
  reset (**APPROVAL**, it overwrites shared app data and other runs' reservations):
  `curl -s -X POST http://localhost:8080/tdaas/reset`
- Otherwise skip. Fresh clones (step 4) isolate this run anyway.

## 4. Data and stubs for this run (auto, STOP on failure)

```bash
bash scripts/prepare-run.sh RUN_ID
```
This clones one approve, one decline and one timeout customer, reserves them under
RUN_ID, exports `stubs/credit-scenarios.csv`, generates the WireMock mappings and writes
`target/run-data.json`.

## 5. Verify the stubs (auto, STOP on failure)

```bash
python scripts/verify-stubs.py
```
It must report `0 mismatch`.

## 6. Smoke tests and SQL checks (auto)

```bash
mvn -B -pl env-tests test -Dgroups=smoke
mvn -B -pl env-tests test -Dgroups=sqlcheck
```
Record `Tests run / Failures / Errors` for each. Classify every failure as one of:
- **test bug**: the test is wrong,
- **environment problem**: infrastructure or config,
- **app behaviour**: bank-api really does this.

Quote the assertion message as evidence. Don't fix code; report it.

## 7. Release reservations (auto, ALWAYS; also after a failure in steps 4–6)

```bash
curl -s -H 'Content-Type: application/json' -d '{"runId":"RUN_ID"}' -X POST http://localhost:8080/tdaas/release
```

## 8. Report (auto)

Write `reports/run-RUN_ID.md` with:
1. The run id, start and end times, overall result (PASS / FAIL / STOPPED at step N).
2. A table of steps 1–7: command, result, key evidence such as counts or test totals.
3. Approvals: what was asked, and whether it was approved or denied.
4. Failures with their classification and evidence.
5. The last audit-log lines for this run: `python scripts/audit-tail.py 40 --agent env-agent`.

## 9. Teardown (APPROVAL, only if the human asked for it)

```bash
docker compose down
```
This stops the containers and **keeps** the data volume. Removing the volume (`-v`) is
never done by the agent.
