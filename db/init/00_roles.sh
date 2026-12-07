#!/bin/bash
# Creates the login roles. Runs once, on a fresh volume, as the superuser (tdm_owner).
#   bank_app  - used by bank-api: read/write on app and tdm, no access to source or golden
#   agent_ro  - used by the AI agent: SELECT on app, golden, tdm; NO access to source
set -euo pipefail

psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB" \
     -v bank_pw="$BANK_APP_PASSWORD" -v agent_pw="$AGENT_RO_PASSWORD" <<'SQL'
CREATE ROLE bank_app LOGIN PASSWORD :'bank_pw';
CREATE ROLE agent_ro LOGIN PASSWORD :'agent_pw';
SQL
