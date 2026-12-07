#!/usr/bin/env bash
# Rebuild the masked golden copy from source (db/sql/build_golden.sql).
# Overwrites shared golden data -> approval-gated for the agent (Phase 5).
# Does NOT touch app; run POST /tdaas/reset afterwards to load the new golden copy.
# Uses the MASK_KEY the postgres container was started with, so output matches first init.
set -euo pipefail
cd "$(dirname "$0")/.."

docker compose exec -T postgres sh -c \
    'psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB" -v mask_key="$MASK_KEY" -f /db/sql/build_golden.sql'
