#!/bin/bash
# First init only: build the masked golden copy from source.
# The same SQL is re-run later by scripts/build-golden.sh (an approval-gated action).
set -euo pipefail

psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB" \
     -v mask_key="$MASK_KEY" -f /db/sql/build_golden.sql
