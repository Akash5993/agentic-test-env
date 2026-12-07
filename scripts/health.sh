#!/usr/bin/env bash
# Health check from the host. Each check proves the service ANSWERS CORRECTLY,
# not just that its container is running. Exit code = number of failed checks.
set -uo pipefail
cd "$(dirname "$0")/.."

BANK_URL=${BANK_URL:-http://localhost:8080}
WIREMOCK_URL=${WIREMOCK_URL:-http://localhost:8081}
failures=0

check() {   # check <name> <command...>
    local name=$1; shift
    if output=$("$@" 2>&1); then
        printf 'PASS  %-34s %s\n' "$name" "$output"
    else
        printf 'FAIL  %-34s %s\n' "$name" "$output"
        failures=$((failures + 1))
    fi
}

compose_health() {   # docker's own view of the container health check
    local status
    status=$(docker inspect --format '{{.State.Health.Status}}' "$(docker compose ps -q "$1")" 2>&1)
    echo "$status"
    [ "$status" = healthy ]
}

postgres_data() {   # golden and app both populated, queried as the read-only role
    local out
    out=$(docker compose exec -T -e PGPASSWORD="${AGENT_RO_PASSWORD:-agent_ro_local}" postgres \
          psql -h 127.0.0.1 -U agent_ro -d bank -tAc \
          "select (select count(*) from golden.customers) || ' golden customers, ' || (select count(*) from app.accounts) || ' app accounts'")
    echo "$out"
    [[ "$out" =~ ^[1-9][0-9]*\ golden.*\ [1-9][0-9]*\ app ]]
}

body_contains() {   # body_contains <url> <text>
    local body
    body=$(curl -fsS --max-time 5 "$1") || { echo "no answer from $1"; return 1; }
    echo "${body:0:90}"
    [[ "$body" == *"$2"* ]]
}

check "postgres container health"   compose_health postgres
check "wiremock container health"   compose_health wiremock
check "bank-api container health"   compose_health bank-api
check "postgres data (agent_ro)"    postgres_data
check "wiremock /health-probe"      body_contains "$WIREMOCK_URL/health-probe" '"status":"UP"'
check "bank-api /actuator/health"   body_contains "$BANK_URL/actuator/health" '"db":{"status":"UP"'
check "bank-api GET /accounts/1"    body_contains "$BANK_URL/accounts/1" '"accountId":1'

echo "----"
if [ "$failures" -eq 0 ]; then echo "HEALTH: ALL PASS"; else echo "HEALTH: $failures FAILED"; fi
exit "$failures"
