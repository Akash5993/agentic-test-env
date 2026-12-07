-- First init only: load app from golden, so the environment is usable as soon as
-- it is healthy. Later runs use POST /tdaas/reset, which calls the same function.
\set ON_ERROR_STOP on

SELECT * FROM tdm.restore_app_from_golden();
