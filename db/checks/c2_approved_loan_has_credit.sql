-- run-as: agent_ro
-- C2: every APPROVED loan has exactly one LOAN_CREDIT, for the loan amount, on the loan's
-- account; and no other loan has one. MUST RETURN 0 ROWS.
SELECT l.loan_id, l.status, l.amount,
       count(t.txn_id) AS credits,
       sum(t.amount)   AS credited,
       'approved loan without exactly one matching LOAN_CREDIT' AS problem
FROM app.loans l
LEFT JOIN app.transactions t
       ON t.loan_id = l.loan_id AND t.txn_type = 'LOAN_CREDIT' AND t.account_id = l.account_id
WHERE l.status = 'APPROVED'
GROUP BY l.loan_id, l.status, l.amount
HAVING count(t.txn_id) <> 1 OR sum(t.amount) <> l.amount
UNION ALL
SELECT l.loan_id, l.status, l.amount, 1, t.amount, 'LOAN_CREDIT on a loan that is not APPROVED'
FROM app.loans l JOIN app.transactions t ON t.loan_id = l.loan_id
WHERE l.status <> 'APPROVED'
UNION ALL
SELECT l.loan_id, l.status, l.amount, 1, t.amount, 'LOAN_CREDIT on a different account than the loan'
FROM app.loans l JOIN app.transactions t ON t.loan_id = l.loan_id
WHERE t.account_id <> l.account_id;
