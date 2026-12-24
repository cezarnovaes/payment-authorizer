-- Reads the whole database and prints one row per check. Every number must be 0.
-- Changes nothing. The caller opens the transaction: audit.sh a read-only snapshot, negative-check.sh one that it
-- damages first and rolls back. The variables hold what the load test's clients were told (see audit.sh).
WITH ledger_by_account AS (
    SELECT account_id, sum(balance_delta) AS balance, sum(held_delta) AS held
    FROM ledger_entries GROUP BY account_id
), open_by_account AS (
    SELECT account_id, sum(amount - captured - released) AS held
    FROM authorizations WHERE status <> 'DECLINED' GROUP BY account_id
), ledger_by_authorization AS (
    SELECT authorization_id,
           count(*) FILTER (WHERE type = 'HOLD')                               AS holds,
           sum(held_delta) FILTER (WHERE type = 'HOLD')                        AS held,
           sum(-balance_delta) FILTER (WHERE type = 'CAPTURE')                 AS captured,
           sum(-held_delta) FILTER (WHERE type IN ('VOID', 'EXPIRY'))          AS released,
           sum(balance_delta) FILTER (WHERE type = 'REFUND')                   AS refunded,
           count(*) FILTER (WHERE CASE type
               WHEN 'HOLD'    THEN balance_delta <> 0 OR held_delta <= 0
               WHEN 'CAPTURE' THEN balance_delta >= 0 OR held_delta <> balance_delta
               WHEN 'REFUND'  THEN balance_delta <= 0 OR held_delta <> 0
               WHEN 'OPENING' THEN true
               ELSE balance_delta <> 0 OR held_delta >= 0 END)                 AS malformed
    FROM ledger_entries WHERE authorization_id IS NOT NULL GROUP BY authorization_id
), this_run AS (
    SELECT count(*) FILTER (WHERE status <> 'DECLINED') AS approved,
           count(*) FILTER (WHERE status = 'DECLINED')  AS declined,
           count(*) FILTER (WHERE status = 'VOIDED')    AS voided,
           coalesce(sum(captured), 0)                   AS captured,
           coalesce(sum(refunded), 0)                   AS refunded
    FROM authorizations WHERE starts_with(reference, :'run' || '-')
)
SELECT 'accounts whose balance is not the sum of their ledger' AS "check", count(*) AS "errors"
FROM accounts a LEFT JOIN ledger_by_account l ON l.account_id = a.id
WHERE a.balance <> coalesce(l.balance, 0)
UNION ALL
SELECT 'accounts whose held amount is not the sum of their ledger', count(*)
FROM accounts a LEFT JOIN ledger_by_account l ON l.account_id = a.id
WHERE a.held <> coalesce(l.held, 0)
UNION ALL
SELECT 'accounts whose held amount is not the sum of their open authorizations', count(*)
FROM accounts a LEFT JOIN open_by_account o ON o.account_id = a.id
WHERE a.held <> coalesce(o.held, 0)
UNION ALL
SELECT 'authorizations that do not match their ledger entries', count(*)
FROM authorizations a LEFT JOIN ledger_by_authorization l ON l.authorization_id = a.id
WHERE CASE WHEN a.status = 'DECLINED' THEN l.authorization_id IS NOT NULL
      ELSE (coalesce(l.holds, 0), coalesce(l.held, 0), coalesce(l.captured, 0), coalesce(l.released, 0), coalesce(l.refunded, 0), coalesce(l.malformed, 0))
           <> (1, a.amount, a.captured, a.released, a.refunded, 0) END
UNION ALL
SELECT 'ledger entries on another account than their authorization', count(*)
FROM ledger_entries l JOIN authorizations a ON a.id = l.authorization_id
WHERE l.account_id <> a.account_id
UNION ALL
SELECT 'references authorized more than once by the same merchant', count(*)
FROM (SELECT 1 FROM authorizations GROUP BY merchant_id, reference HAVING count(*) > 1) repeated
UNION ALL
SELECT 'accounts below zero or holding more than they have', count(*)
FROM accounts WHERE balance < 0 OR held < 0 OR held > balance
UNION ALL
SELECT 'authorizations with a negative amount or more than was authorized', count(*)
FROM authorizations
WHERE least(captured, released, refunded) < 0 OR amount <= 0 OR captured + released > amount OR refunded > captured
UNION ALL
SELECT 'approvals told to clients minus approvals stored', abs(:approved - approved) FROM this_run
UNION ALL
SELECT 'declines told to clients minus declines stored', abs(:declined - declined) FROM this_run
UNION ALL
SELECT 'voids told to clients minus voids stored', abs(:voided - voided) FROM this_run
UNION ALL
SELECT 'cents captured told to clients minus cents stored', abs(:captured_cents - captured) FROM this_run
UNION ALL
SELECT 'cents refunded told to clients minus cents stored', abs(:refunded_cents - refunded) FROM this_run;
