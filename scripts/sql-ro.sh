#!/usr/bin/env bash
# Read-only SQL for the agent: runs as agent_ro (SELECT on app, golden, tdm; no access to
# source). Even if a write statement got past every other guard, the database refuses it.
# Usage: scripts/sql-ro.sh "SELECT ..."
set -euo pipefail
cd "$(dirname "$0")/.."

docker compose exec -T -e PGPASSWORD="${AGENT_RO_PASSWORD:-agent_ro_local}" postgres \
    psql -h 127.0.0.1 -U agent_ro -d bank -v ON_ERROR_STOP=1 -c "$1"
