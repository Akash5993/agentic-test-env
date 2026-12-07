-- Build the golden copy: source -> golden, with deterministic masking.
-- Run as tdm_owner with:  psql -v mask_key=... -f build_golden.sql
-- Masked: ssn, first_name, last_name, address_line, city, postcode, date_of_birth.
-- Kept:   ids, balances, amounts, dates, statuses (not PII; needed for realistic tests).
\set ON_ERROR_STOP on

SELECT set_config('tdm.mask_key', :'mask_key', false) IS NOT NULL AS mask_key_set;

BEGIN;

-- children first
DELETE FROM golden.credit_scenarios;
DELETE FROM golden.transactions;
DELETE FROM golden.loans;
DELETE FROM golden.accounts;
DELETE FROM golden.customers;

-- parents first
INSERT INTO golden.customers (customer_id, ssn, first_name, last_name,
                              address_line, city, postcode, date_of_birth)
SELECT customer_id,
       tdm.mask_ssn(ssn),
       tdm.mask_first_name(first_name),
       tdm.mask_last_name(last_name),
       tdm.mask_address(address_line),
       tdm.mask_city(city),
       tdm.mask_postcode(postcode),
       tdm.mask_dob(date_of_birth, ssn)
FROM source.customers;

INSERT INTO golden.accounts     SELECT * FROM source.accounts;
INSERT INTO golden.loans        SELECT * FROM source.loans;
INSERT INTO golden.transactions SELECT * FROM source.transactions;

-- The same mask_ssn() is applied to the bureau extract, so it still joins.
INSERT INTO golden.credit_scenarios (ssn, decision, delay_ms)
SELECT tdm.mask_ssn(ssn),
       CASE scenario WHEN 'DECLINE' THEN 'DECLINED' ELSE 'APPROVED' END,
       CASE scenario WHEN 'TIMEOUT' THEN 5000 ELSE 0 END
FROM source.credit_profiles;

COMMIT;

SELECT 'golden.customers' AS table_name, count(*) FROM golden.customers
UNION ALL SELECT 'golden.accounts', count(*) FROM golden.accounts
UNION ALL SELECT 'golden.loans', count(*) FROM golden.loans
UNION ALL SELECT 'golden.transactions', count(*) FROM golden.transactions
UNION ALL SELECT 'golden.credit_scenarios', count(*) FROM golden.credit_scenarios;
