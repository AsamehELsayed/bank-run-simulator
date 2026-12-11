-- Every row must report 0 after a load run. The load bank is all cash, so shortfall and failure are not exercised
-- here; the concurrency tests cover them. settled_after_failure compares with the failing transaction's start time,
-- so a withdrawal that committed while that transaction was still waiting for its locks would be flagged too.
SELECT 'unbalanced_entries' AS check_name, COUNT(*) AS violations
  FROM (SELECT entry_id FROM posting GROUP BY entry_id HAVING SUM(amount_minor) <> 0) u
UNION ALL
SELECT 'trial_balance', COUNT(*) FROM (SELECT 1 FROM posting HAVING SUM(amount_minor) <> 0) t
UNION ALL
SELECT 'projection_drift', COUNT(*)
  FROM account_balance ab
  LEFT JOIN (SELECT account_id, SUM(amount_minor) AS s FROM posting GROUP BY account_id) p USING (account_id)
 WHERE ab.balance_minor <> ab.normal_sign * COALESCE(p.s, 0)
UNION ALL
SELECT 'negative_balance', COUNT(*) FROM account_balance WHERE NOT allow_negative AND balance_minor < 0
UNION ALL
SELECT 'settled_without_one_entry', COUNT(*)
  FROM withdrawal_request w LEFT JOIN journal_entry e ON e.idempotency_key = 'withdrawal:' || w.idempotency_key
 WHERE (w.status = 'SETTLED') <> (e.id IS NOT NULL)
UNION ALL
SELECT 'entry_without_request', COUNT(*)
  FROM journal_entry e LEFT JOIN withdrawal_request w ON e.idempotency_key = 'withdrawal:' || w.idempotency_key
 WHERE e.kind = 'WITHDRAWAL' AND e.sim_run_id IS NULL AND w.id IS NULL
UNION ALL
SELECT 'settled_amount_mismatch', COUNT(*)
  FROM withdrawal_request w
 WHERE w.status = 'SETTLED' AND NOT EXISTS (SELECT 1 FROM posting p WHERE p.entry_id = w.journal_entry_id
       AND p.account_id = w.account_id AND p.amount_minor = w.amount_minor)
UNION ALL
SELECT 'settled_after_failure', COUNT(*)
  FROM withdrawal_request w JOIN account a ON a.id = w.account_id
  JOIN bank_treasury t ON t.bank_id = a.bank_id
 WHERE w.status = 'SETTLED' AND t.status = 'FAILED' AND w.settled_at > t.failed_at
   AND t.failed_by_key <> 'waterfall:' || w.idempotency_key;
