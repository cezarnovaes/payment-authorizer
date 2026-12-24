#!/usr/bin/env bash
# An audit that cannot fail proves nothing. This damages the database in one way per check, and expects exactly the
# checks named for it to turn red. Each damage lives in a transaction that is rolled back. Only for kind clusters.
# Usage: load/negative-check.sh <results directory of a finished run> [kube context, default kind-authorizer]
set -euo pipefail
cd "$(dirname "$0")/.."
results=${1:?results directory of a finished run}
export CONTEXT=${2:-kind-authorizer}
[[ $CONTEXT == kind-* ]] || { echo "Refusing to damage $CONTEXT: only kind clusters" >&2; exit 2; }
run=$(sed -n 's/^  "run": "\(.*\)",$/\1/p' "$results/summary.json")
mine="starts_with(reference, '$run-')"
failed=0

# expect <what is damaged> <SQL> <part of the name of each check that must turn red>...
expect() {
  local name=$1 sql=$2 output code=0 red
  shift 2
  output=$(DAMAGE=$sql load/audit.sh "$results") || code=$?
  red=$(grep -c '^RED' <<<"$output" || true)
  for check in "$@"; do grep -q "^RED .*$check" <<<"$output" || code=99; done
  if [ "$code" = 1 ] && [ "$red" = $# ]; then
    echo "ok    $name: $red red"
  else
    echo "WRONG $name: expected $# red ($*), exit code $code"; echo "$output"; failed=1
  fi
}

load/audit.sh "$results" >/dev/null || { echo 'The audit must be green before the damage' >&2; exit 2; }

expect 'one cent more in one balance' \
  "UPDATE accounts SET balance = balance + 1 WHERE id = (SELECT id FROM accounts LIMIT 1);" \
  'balance is not the sum'
expect 'one cent more held in one account' \
  "UPDATE accounts SET held = held + 1 WHERE id = (SELECT id FROM accounts WHERE held < balance LIMIT 1);" \
  'held amount is not the sum of their ledger' 'held amount is not the sum of their open'
expect 'an account that holds more than it has' \
  "ALTER TABLE accounts DROP CONSTRAINT held_within_balance;
   INSERT INTO accounts (id, currency, balance, held) VALUES (gen_random_uuid(), 'USD', 0, 1);" \
  'held amount is not the sum of their ledger' 'held amount is not the sum of their open' 'holding more than they have'
expect 'a capture larger than the authorization' \
  "ALTER TABLE authorizations DROP CONSTRAINT never_more_than_authorized, DROP CONSTRAINT status_matches_money;
   UPDATE authorizations SET captured = amount + 1 WHERE id = (SELECT id FROM authorizations WHERE $mine AND status = 'AUTHORIZED' LIMIT 1);" \
  'held amount is not the sum of their open' 'do not match their ledger' 'more than was authorized' 'cents captured'
expect 'a ledger entry on the wrong account' \
  "ALTER TABLE ledger_entries DISABLE TRIGGER ledger_append_only;
   UPDATE ledger_entries l SET account_id = (SELECT id FROM accounts WHERE id <> l.account_id LIMIT 1)
   WHERE id = (SELECT min(id) FROM ledger_entries WHERE type = 'HOLD');" \
  'held amount is not the sum of their ledger' 'on another account'
expect 'a payment authorized twice' \
  "INSERT INTO authorizations (id, account_id, merchant_id, reference, currency, amount, status, decline_reason, expires_at)
   SELECT gen_random_uuid(), account_id, merchant_id, reference, currency, amount, 'DECLINED', 'INSUFFICIENT_FUNDS', expires_at
   FROM authorizations WHERE $mine LIMIT 1;" \
  'more than once' 'declines told'
expect 'an approval the client was told about and the database lost' \
  "UPDATE authorizations SET reference = 'lost' WHERE id = (SELECT id FROM authorizations WHERE $mine AND status = 'AUTHORIZED' LIMIT 1);" \
  'approvals told'
expect 'a void the client was told about and the database lost' \
  "UPDATE authorizations SET reference = 'lost' WHERE id = (SELECT id FROM authorizations WHERE $mine AND status = 'VOIDED' LIMIT 1);" \
  'approvals told' 'voids told'
expect 'one cent of a refund lost' \
  "UPDATE authorizations SET refunded = refunded - 1 WHERE id = (SELECT id FROM authorizations WHERE $mine AND refunded > 0 LIMIT 1);" \
  'do not match their ledger' 'cents refunded'

load/audit.sh "$results" >/dev/null || { echo 'The damage was not rolled back' >&2; exit 2; }
[ "$failed" = 0 ] && echo 'The audit sees every kind of damage, and is green again without it'
exit "$failed"
