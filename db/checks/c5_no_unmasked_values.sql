-- run-as: tdm_owner
-- C5: no unmasked values in app or golden. MUST RETURN 0 ROWS.
-- Run as tdm_owner (the only role that can read source).
-- Exact by construction: masking word lists share no entries with the source lists,
-- and masked SSNs (9xx) can't overlap source SSNs (666).
-- Not checked: postcode and date_of_birth. Both are random-looking numbers/dates that can
-- coincide by chance with a source value, and neither identifies a person on its own.
WITH masked AS (
    SELECT 'app' AS schema_name, customer_id, ssn, first_name, last_name, address_line, city
    FROM app.customers
    UNION ALL
    SELECT 'golden', customer_id, ssn, first_name, last_name, address_line, city
    FROM golden.customers
),
scenario_ssns AS (
    SELECT 'tdm.credit_scenarios' AS where_found, ssn FROM tdm.credit_scenarios
    UNION ALL
    SELECT 'golden.credit_scenarios', ssn FROM golden.credit_scenarios
)
SELECT schema_name AS where_found, customer_id, 'ssn is a source value' AS problem
FROM masked WHERE ssn IN (SELECT ssn FROM source.customers)
UNION ALL
SELECT schema_name, customer_id, 'ssn outside 9xx masked range'
FROM masked WHERE ssn !~ '^9\d{2}-\d{2}-\d{4}$'
UNION ALL
SELECT schema_name, customer_id, 'first_name is a source value'
FROM masked WHERE first_name IN (SELECT first_name FROM source.customers)
UNION ALL
SELECT schema_name, customer_id, 'last_name is a source value'
FROM masked WHERE last_name IN (SELECT last_name FROM source.customers)
UNION ALL
SELECT schema_name, customer_id, 'address_line is a source value'
FROM masked WHERE address_line IN (SELECT address_line FROM source.customers)
UNION ALL
SELECT schema_name, customer_id, 'city is a source value'
FROM masked WHERE city IN (SELECT city FROM source.customers)
UNION ALL
SELECT where_found, NULL, 'scenario ssn is a source value'
FROM scenario_ssns WHERE ssn IN (SELECT ssn FROM source.credit_profiles);
