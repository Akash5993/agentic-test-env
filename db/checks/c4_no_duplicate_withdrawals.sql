-- run-as: agent_ro
-- C4: no two WITHDRAWALs of the same amount on the same account within 60 seconds.
-- MUST RETURN 0 ROWS. The 60-second rule is a business decision (REVIEW.md D-01).
SELECT t1.account_id, t1.amount, t1.txn_id AS first_txn, t2.txn_id AS second_txn,
       t2.created_at - t1.created_at AS gap
FROM app.transactions t1
JOIN app.transactions t2
  ON  t2.account_id = t1.account_id
  AND t2.amount     = t1.amount
  AND t2.txn_id     > t1.txn_id
  AND t2.created_at >= t1.created_at
  AND t2.created_at <  t1.created_at + interval '60 seconds'
WHERE t1.txn_type = 'WITHDRAWAL' AND t2.txn_type = 'WITHDRAWAL';
