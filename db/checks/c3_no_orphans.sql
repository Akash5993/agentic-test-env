-- run-as: agent_ro
-- C3: no orphan or mismatched rows that foreign keys alone can't prevent. MUST RETURN 0 ROWS.
-- (Plain FK orphans are impossible: every relationship has a FOREIGN KEY constraint.)
SELECT 'loan' AS kind, l.loan_id AS id, 'loan customer differs from its account owner' AS problem
FROM app.loans l JOIN app.accounts a ON a.account_id = l.account_id
WHERE a.customer_id <> l.customer_id
UNION ALL
SELECT 'credit_scenario', NULL, 'scenario for an SSN no customer has: ' || s.ssn
FROM tdm.credit_scenarios s
WHERE NOT EXISTS (SELECT 1 FROM app.customers c WHERE c.ssn = s.ssn)
UNION ALL
SELECT 'customer', c.customer_id, 'customer has no credit scenario (stub would answer 404)'
FROM app.customers c
WHERE NOT EXISTS (SELECT 1 FROM tdm.credit_scenarios s WHERE s.ssn = c.ssn)
UNION ALL
SELECT 'customer', c.customer_id, 'customer has no account'
FROM app.customers c
WHERE NOT EXISTS (SELECT 1 FROM app.accounts a WHERE a.customer_id = c.customer_id);
