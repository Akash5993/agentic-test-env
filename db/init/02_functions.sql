-- Masking functions and the golden-copy restore function.
\set ON_ERROR_STOP on

-- ---------------------------------------------------------------------------
-- Masking
-- Deterministic: same input + same key => same output.
-- HMAC with a secret key (not a plain hash): there are only ~10^9 SSNs, so a
-- plain hash could be reversed by hashing every possible SSN.
-- The key is read from the session setting tdm.mask_key; if it is not set,
-- current_setting() raises an error, so masking can never run without a key.
-- ---------------------------------------------------------------------------

-- A positive 60-bit number derived from (purpose, value).
-- "purpose" keeps fields independent: the same text masked as a first name
-- and as a city does not produce related numbers.
CREATE FUNCTION tdm.h(purpose text, value text) RETURNS bigint
LANGUAGE sql STABLE AS $$
    SELECT ('x' || substr(encode(
               hmac(purpose || ':' || value, current_setting('tdm.mask_key'), 'sha256'),
               'hex'), 1, 15))::bit(60)::bigint
$$;

-- 9AA-GG-SSSS with area 900-989. Area 990-999 is reserved for clones.
CREATE FUNCTION tdm.mask_ssn(ssn text) RETURNS text
LANGUAGE sql STABLE AS $$
    SELECT format('%s-%s-%s',
                  900 + (n % 90),
                  lpad((1 + (n / 90) % 99)::text, 2, '0'),
                  lpad((1 + (n / 8910) % 9999)::text, 4, '0'))
    FROM (SELECT tdm.h('ssn', ssn) AS n) x
$$;

-- Masked values come from these lists. They share NO entries with the lists
-- used to generate source data (03_source_data.sql), which makes the
-- "no source values remain" check exact.
CREATE FUNCTION tdm.pick(purpose text, value text, list text[]) RETURNS text
LANGUAGE sql STABLE AS $$
    SELECT list[1 + tdm.h(purpose, value) % array_length(list, 1)]
$$;

CREATE FUNCTION tdm.mask_first_name(v text) RETURNS text
LANGUAGE sql STABLE AS $$
    SELECT tdm.pick('first', v, ARRAY['Avery','Blake','Casey','Dana','Elliot','Finley',
        'Gray','Harper','Indigo','Jules','Kai','Lane','Morgan','Noel','Oakley','Parker',
        'Quinn','Reese','Sage','Tatum','Vale','Wren','Yael','Zion'])
$$;

CREATE FUNCTION tdm.mask_last_name(v text) RETURNS text
LANGUAGE sql STABLE AS $$
    SELECT tdm.pick('last', v, ARRAY['Ashdown','Brightwater','Coldfield','Dunmore',
        'Eastbrook','Fairholm','Greyfield','Hollowell','Ironside','Juniper','Kettleby',
        'Larchmont','Millbrook','Northcott','Oakhurst','Pennywell','Quarrydale',
        'Rookwood','Stonebridge','Thornbury'])
$$;

CREATE FUNCTION tdm.mask_address(v text) RETURNS text
LANGUAGE sql STABLE AS $$
    SELECT (100 + tdm.h('addr_no', v) % 9000)::text || ' ' ||
           tdm.pick('street', v, ARRAY['Testbed Way','Sandbox Row','Fixture Court',
               'Stub Street','Harness Lane','Synthetic Place','Golden Copy Road',
               'Lab Terrace','Staging Crescent','Baseline Avenue'])
$$;

CREATE FUNCTION tdm.mask_city(v text) RETURNS text
LANGUAGE sql STABLE AS $$
    SELECT tdm.pick('city', v, ARRAY['Maskton','Goldenvale','Cloneford',
        'Stubbington','Fixtureville','Mockridge'])
$$;

CREATE FUNCTION tdm.mask_postcode(v text) RETURNS text
LANGUAGE sql STABLE AS $$
    SELECT (10000 + tdm.h('postcode', v) % 90000)::text
$$;

-- Shift date of birth by -90..+90 days, keyed on the person's SSN.
CREATE FUNCTION tdm.mask_dob(dob date, ssn text) RETURNS date
LANGUAGE sql STABLE AS $$
    SELECT dob + (tdm.h('dob', ssn) % 181)::int - 90
$$;

-- ---------------------------------------------------------------------------
-- Golden-copy restore. The ONE implementation, used by:
--   * first init (06_load_app.sql)
--   * POST /tdaas/reset (bank-api takes the advisory lock, then calls this)
-- SECURITY DEFINER: bank_app may run it without being able to read golden itself.
-- ---------------------------------------------------------------------------
CREATE FUNCTION tdm.restore_app_from_golden()
RETURNS TABLE (table_name text, row_count bigint)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    -- children first
    DELETE FROM tdm.reservations;
    DELETE FROM tdm.credit_scenarios;
    DELETE FROM app.transactions;
    DELETE FROM app.loans;
    DELETE FROM app.accounts;
    DELETE FROM app.customers;

    -- parents first
    INSERT INTO app.customers    SELECT * FROM golden.customers;
    INSERT INTO app.accounts     SELECT * FROM golden.accounts;
    INSERT INTO app.loans        SELECT * FROM golden.loans;
    INSERT INTO app.transactions SELECT * FROM golden.transactions;
    INSERT INTO tdm.credit_scenarios SELECT * FROM golden.credit_scenarios;

    -- new rows (API calls, clones) get IDs above the golden ones
    PERFORM setval(pg_get_serial_sequence('app.customers', 'customer_id'),
                   (SELECT coalesce(max(customer_id), 0) + 1 FROM app.customers), false);
    PERFORM setval(pg_get_serial_sequence('app.accounts', 'account_id'),
                   (SELECT coalesce(max(account_id), 0) + 1 FROM app.accounts), false);
    PERFORM setval(pg_get_serial_sequence('app.loans', 'loan_id'),
                   (SELECT coalesce(max(loan_id), 0) + 1 FROM app.loans), false);
    PERFORM setval(pg_get_serial_sequence('app.transactions', 'txn_id'),
                   (SELECT coalesce(max(txn_id), 0) + 1 FROM app.transactions), false);
    PERFORM setval('tdm.clone_ssn_seq', 1, false);

    RETURN QUERY
        SELECT 'customers',        count(*) FROM app.customers
        UNION ALL SELECT 'accounts',         count(*) FROM app.accounts
        UNION ALL SELECT 'loans',            count(*) FROM app.loans
        UNION ALL SELECT 'transactions',     count(*) FROM app.transactions
        UNION ALL SELECT 'credit_scenarios', count(*) FROM tdm.credit_scenarios;
END
$$;
