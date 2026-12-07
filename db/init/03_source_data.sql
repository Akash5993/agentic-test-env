-- Synthetic "production" data. Entirely fake; no real PII.
--   * SSNs use area 666, which the US SSA never issues, so they look real but
--     cannot belong to anyone. Masked SSNs use 900-999.
--   * Names/streets/cities come from lists that share no entries with the
--     masking lists in 02_functions.sql.
-- setseed() makes random() repeatable, so every fresh volume gets the same data.
\set ON_ERROR_STOP on

SELECT setseed(0.42);

-- 200 customers
INSERT INTO source.customers (customer_id, ssn, first_name, last_name,
                              address_line, city, postcode, date_of_birth)
SELECT i,
       format('666-%s-%s', lpad((1 + i % 99)::text, 2, '0'), lpad((1000 + i)::text, 4, '0')),
       (ARRAY['James','Mary','Robert','Patricia','John','Jennifer','Michael','Linda',
              'David','Elizabeth','William','Barbara','Richard','Susan','Joseph',
              'Jessica','Thomas','Sarah','Charles','Karen'])[1 + floor(random() * 20)::int],
       (ARRAY['Smith','Johnson','Williams','Brown','Jones','Garcia','Miller','Davis',
              'Rodriguez','Martinez','Hernandez','Lopez','Gonzalez','Wilson','Anderson',
              'Thomas','Taylor','Moore','Jackson','Martin'])[1 + floor(random() * 20)::int],
       (1 + floor(random() * 999))::int || ' ' ||
       (ARRAY['Main St','Oak Ave','Maple Dr','Cedar Ln','Elm St','Pine Rd',
              'Washington Ave','Lake Dr','Hill St','Park Ave'])[1 + floor(random() * 10)::int],
       (ARRAY['Sampleton','Exampleville','Demoburg','Testford','Mockbury'])[1 + floor(random() * 5)::int],
       (10000 + floor(random() * 90000))::int::text,
       date '1950-01-01' + floor(random() * 20000)::int
FROM generate_series(1, 200) AS i;

-- Every customer has a CHECKING account; about 3 in 4 also have SAVINGS.
-- Balance is set to 0 here and calculated from transactions at the end.
INSERT INTO source.accounts (customer_id, account_type, balance)
SELECT customer_id, 'CHECKING', 0 FROM source.customers ORDER BY customer_id;

INSERT INTO source.accounts (customer_id, account_type, balance)
SELECT customer_id, 'SAVINGS', 0 FROM source.customers
WHERE random() < 0.75 ORDER BY customer_id;

-- Opening deposit (1,000 - 5,000) about a year ago.
INSERT INTO source.transactions (account_id, txn_type, amount, created_at)
SELECT account_id, 'DEPOSIT', round((1000 + random() * 4000)::numeric, 2),
       timestamptz '2025-11-01 09:00+00' + account_id * interval '7 minutes'
FROM source.accounts ORDER BY account_id;

-- One later deposit and three withdrawals per account, on different days.
-- Each withdrawal is at most 1/5 of the opening deposit, so balances stay >= 0.
INSERT INTO source.transactions (account_id, txn_type, amount, created_at)
SELECT a.account_id, 'DEPOSIT', round((50 + random() * 950)::numeric, 2),
       timestamptz '2026-02-01 10:00+00' + a.account_id * interval '5 minutes'
FROM source.accounts a ORDER BY a.account_id;

INSERT INTO source.transactions (account_id, txn_type, amount, created_at)
SELECT o.account_id, 'WITHDRAWAL', round((random() * o.amount / 5)::numeric + 1, 2),
       timestamptz '2026-03-01 12:00+00' + n * interval '20 days' + o.account_id * interval '3 minutes'
FROM source.transactions o
CROSS JOIN generate_series(1, 3) AS n
WHERE o.txn_type = 'DEPOSIT' AND o.created_at < '2026-01-01'
ORDER BY o.account_id, n;

-- 60 loans on CHECKING accounts: roughly 3 in 4 approved.
INSERT INTO source.loans (customer_id, account_id, amount, term_months, status,
                          credit_reference, created_at)
SELECT a.customer_id, a.account_id,
       (1000 * (1 + floor(random() * 20)))::numeric(12,2),
       (ARRAY[12, 24, 36, 60])[1 + floor(random() * 4)::int],
       CASE WHEN random() < 0.75 THEN 'APPROVED' ELSE 'DECLINED' END,
       'CR-' || lpad(a.account_id::text, 6, '0'),
       timestamptz '2026-06-01 14:00+00' + a.account_id * interval '1 hour'
FROM source.accounts a
WHERE a.account_type = 'CHECKING' AND a.customer_id % 10 IN (3, 6, 9)
ORDER BY a.account_id;

-- Each APPROVED loan credits its account (LOAN_CREDIT, same amount).
INSERT INTO source.transactions (account_id, loan_id, txn_type, amount, created_at)
SELECT account_id, loan_id, 'LOAN_CREDIT', amount, created_at
FROM source.loans WHERE status = 'APPROVED' ORDER BY loan_id;

-- balance = deposits + loan credits - withdrawals
UPDATE source.accounts a
SET balance = t.total
FROM (SELECT account_id,
             sum(CASE WHEN txn_type = 'WITHDRAWAL' THEN -amount ELSE amount END) AS total
      FROM source.transactions GROUP BY account_id) t
WHERE t.account_id = a.account_id;

-- Credit-bureau extract. Score 500-850; < 620 is declined.
-- Every 50th customer is a TIMEOUT scenario (stub answers slower than the client timeout).
INSERT INTO source.credit_profiles (ssn, score, scenario)
SELECT ssn, score,
       CASE WHEN customer_id % 50 = 0 THEN 'TIMEOUT'
            WHEN score < 620          THEN 'DECLINE'
            ELSE 'APPROVE' END
FROM (SELECT customer_id, ssn, 500 + floor(random() * 351)::int AS score
      FROM source.customers ORDER BY customer_id) c;
