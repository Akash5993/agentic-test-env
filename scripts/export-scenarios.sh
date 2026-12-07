#!/usr/bin/env bash
# Export the credit-check scenarios from the database to stubs/credit-scenarios.csv
# (ssn,decision,delayMs). This CSV is the single source for BOTH virtual services:
# WireMock mappings (scripts/gen-stubs.py) and the data-driven IBM RIT stub.
# Runs as the read-only role. Export AFTER clone/reserve so the run's clones are included.
set -euo pipefail
cd "$(dirname "$0")/.."

out=stubs/credit-scenarios.csv
docker compose exec -T -e PGPASSWORD="${AGENT_RO_PASSWORD:-agent_ro_local}" postgres \
    psql -h 127.0.0.1 -U agent_ro -d bank -v ON_ERROR_STOP=1 -c \
    "\copy (SELECT ssn, decision, delay_ms AS \"delayMs\" FROM tdm.credit_scenarios ORDER BY ssn) TO STDOUT WITH CSV HEADER" \
    > "$out"

echo "Exported $(($(wc -l < "$out") - 1)) scenarios to $out"
