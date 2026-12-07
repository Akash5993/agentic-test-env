#!/usr/bin/env bash
# One command runs everything:
#   provision -> health -> prepare run data + stubs -> smoke, SQL checks, data-layer tests
#   -> release reservations -> destructive tests (reset) -> summary
# Usage: scripts/run-all.sh [--non-destructive]
#   --non-destructive  skip the "destructive" tests (they reset shared data). The agent may
#                      run this mode without asking; the full run needs human approval.
# Exit code 0 only if every step passed.
set -uo pipefail
cd "$(dirname "$0")/.."

MODE=full
[ "${1:-}" = "--non-destructive" ] && MODE=non-destructive
RUN_ID=env-$(date +%Y%m%d-%H%M%S)
BANK_URL=${BANK_URL:-http://localhost:8080}
mkdir -p target
LOG=target/run-all-$RUN_ID.log
declare -a RESULTS=()
FAILED=0

step() {   # step <name> <command...>: run, record PASS/FAIL, keep going
    local name=$1; shift
    echo; echo "=== $name ==="
    if "$@" 2>&1 | tee -a "$LOG"; then
        RESULTS+=("PASS  $name")
    else
        RESULTS+=("FAIL  $name"); FAILED=1
    fi
}

tests() {   # tests <JUnit tag expression>
    mvn -B -pl env-tests test -Dgroups="$1" | grep -E "Tests run:|FAIL|ERROR\]  " ; return "${PIPESTATUS[0]}"
}

release() {
    curl -fsS -H 'Content-Type: application/json' -d "{\"runId\": \"$RUN_ID\"}" "$BANK_URL/tdaas/release"; echo
}

echo "Run $RUN_ID ($MODE), log: $LOG"
step "1 provision (compose up --wait)" docker compose up -d --build --wait
step "2 health check"                  bash scripts/health.sh
if [ "$FAILED" -ne 0 ]; then
    echo "Environment not healthy: stopping before tests."
else
    step "3 prepare run data + stubs"  bash scripts/prepare-run.sh "$RUN_ID"
    step "4 smoke + sqlcheck + datalayer tests" tests "smoke | sqlcheck | datalayer"
    step "5 release reservations"      release
    if [ "$MODE" = full ]; then
        step "6 destructive tests (reset)" tests "destructive"
    else
        RESULTS+=("SKIP  6 destructive tests (--non-destructive)")
    fi
fi

echo; echo "=== SUMMARY run $RUN_ID ($MODE) ==="
printf '%s\n' "${RESULTS[@]}"
[ "$FAILED" -eq 0 ] && echo "RESULT: ALL PASSED" || echo "RESULT: FAILED (details in $LOG)"
exit "$FAILED"
