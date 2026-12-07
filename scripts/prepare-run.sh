#!/usr/bin/env bash
# Runbook steps 4-5: test data and stubs for ONE test run.
#   1. clone one APPROVE, one DECLINE and one TIMEOUT template customer (fresh data per run)
#   2. reserve the clones under the run id (parallel runs never share them)
#   3. export scenarios -> CSV -> WireMock mappings (so the stub knows the new SSNs)
#   4. write target/run-data.json for the tests
# Usage: scripts/prepare-run.sh [runId] [--no-stubs]
#   --no-stubs: skip WireMock generation (for the RIT run; the CSV is still exported)
set -euo pipefail
cd "$(dirname "$0")/.."

RUN_ID=${1:-env-$(date +%Y%m%d-%H%M%S)}
BANK_URL=${BANK_URL:-http://localhost:8080}

sql()  { docker compose exec -T -e PGPASSWORD="${AGENT_RO_PASSWORD:-agent_ro_local}" postgres \
             psql -h 127.0.0.1 -U agent_ro -d bank -tAc "$1"; }
post() { curl -fsS -H 'Content-Type: application/json' -d "$2" "$BANK_URL$1"; }
field() { python -c "import json,sys; print(json.load(sys.stdin)['$1'])"; }

# Template: a golden customer (not a clone) with this credit scenario and a CHECKING
# account holding at least 100, so the withdrawal test has money to take.
clone_for() {   # clone_for <role> <decision> <delay condition>
    local template resp customer ssn account
    template=$(sql "SELECT min(c.customer_id) FROM app.customers c
                    JOIN tdm.credit_scenarios s USING (ssn)
                    JOIN app.accounts a ON a.customer_id = c.customer_id
                         AND a.account_type = 'CHECKING' AND a.balance >= 100
                    WHERE c.ssn NOT LIKE '99%' AND s.decision = '$2' AND s.delay_ms $3")
    [ -n "$template" ] || { echo "No template customer for $1" >&2; return 1; }
    resp=$(post /tdaas/clone "{\"templateCustomerId\": $template}")
    customer=$(echo "$resp" | field customerId)
    ssn=$(echo "$resp" | field ssn)
    account=$(sql "SELECT account_id FROM app.accounts WHERE customer_id = $customer AND account_type = 'CHECKING'")
    echo "\"$1\": {\"customerId\": $customer, \"accountId\": $account, \"ssn\": \"$ssn\", \"templateCustomerId\": $template}"
}

approve=$(clone_for approve APPROVED "= 0")
decline=$(clone_for decline DECLINED "= 0")
timeout=$(clone_for timeout APPROVED "> 2000")
ids=$(echo "{$approve, $decline, $timeout}" | python -c \
      "import json,sys; d=json.load(sys.stdin); print(','.join(str(v['customerId']) for v in d.values()))")
post /tdaas/reserve "{\"runId\": \"$RUN_ID\", \"customerIds\": [$ids]}" >/dev/null
echo "Run $RUN_ID: cloned and reserved customers $ids"

bash scripts/export-scenarios.sh
if [ "${2:-}" != "--no-stubs" ]; then
    python scripts/gen-stubs.py
fi

mkdir -p target
echo "{\"runId\": \"$RUN_ID\", $approve, $decline, $timeout}" | python -m json.tool > target/run-data.json
echo "Wrote target/run-data.json"
