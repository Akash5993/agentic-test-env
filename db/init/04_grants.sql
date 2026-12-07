-- Least privilege.
--   bank_app : read/write app + tdm, may run the restore function, no source/golden.
--   agent_ro : read-only on app, golden, tdm. No access to source (unmasked data).
\set ON_ERROR_STOP on

REVOKE ALL ON SCHEMA source, golden, app, tdm FROM PUBLIC;
REVOKE EXECUTE ON ALL FUNCTIONS IN SCHEMA tdm FROM PUBLIC;

GRANT USAGE ON SCHEMA app, tdm TO bank_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA app, tdm TO bank_app;
GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA app, tdm TO bank_app;
GRANT EXECUTE ON FUNCTION tdm.restore_app_from_golden() TO bank_app;

GRANT USAGE ON SCHEMA app, golden, tdm TO agent_ro;
GRANT SELECT ON ALL TABLES IN SCHEMA app, golden, tdm TO agent_ro;
