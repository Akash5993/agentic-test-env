-- run-as: agent_ro
-- C1: every account balance equals its transaction history. MUST RETURN 0 ROWS.
-- history = deposits + loan credits - withdrawals
SELECT a.account_id,
       a.balance,
       coalesce(sum(CASE WHEN t.txn_type = 'WITHDRAWAL' THEN -t.amount ELSE t.amount END), 0) AS history
FROM app.accounts a
LEFT JOIN app.transactions t ON t.account_id = a.account_id
GROUP BY a.account_id, a.balance
HAVING a.balance <> coalesce(sum(CASE WHEN t.txn_type = 'WITHDRAWAL' THEN -t.amount ELSE t.amount END), 0);
