#!/usr/bin/env bash
# Audits the database against itself and against what the clients of one load test were told.
# Prints audit.sql's rows; exits 1 if any is not 0, 2 if the audit could not run.
# Usage: CONTEXT=<kube context> load/audit.sh <results directory>
set -euo pipefail
summary=${1:?results directory}/summary.json
value() { sed -n "s/^  \"$1\": \"\{0,1\}\([^\",]*\)\"\{0,1\},\{0,1\}$/\1/p" "$summary"; }

variables=()
for name in run approved declined voided captured_cents refunded_cents; do
  found=$(value "$name")
  [ -n "$found" ] || { echo "No \"$name\" in $summary" >&2; exit 2; }
  variables+=(--set "$name=$found")
done

rows=$({
  # DAMAGE is SQL that negative-check.sh applies before the audit. It is rolled back like everything else
  if [ -n "${DAMAGE:-}" ]; then echo "BEGIN; $DAMAGE"; else echo 'BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;'; fi
  cat "$(dirname "$0")/audit.sql"
  echo 'ROLLBACK;'
} | "$(dirname "$0")/psql.sh" --no-align --tuples-only --field-separator '|' "${variables[@]}") || exit 2

[ -n "$rows" ] || { echo 'The audit returned nothing' >&2; exit 2; }
echo "$rows" | awk -F '|' '{ printf "%-4s %12s  %s\n", ($2 == "0" ? "ok" : "RED"), $2, $1; if ($2 != "0") red = 1 } END { exit red }'
