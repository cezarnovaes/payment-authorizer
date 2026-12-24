#!/usr/bin/env bash
# Runs the SQL on standard input inside the cluster, with the application's own database secret.
# Usage: CONTEXT=<kube context> load/psql.sh [psql options] < file.sql
set -euo pipefail
cd "$(dirname "$0")"
export MSYS_NO_PATHCONV=1 # Git Bash would rewrite the paths meant for the pod
k() { kubectl --context "${CONTEXT:?}" --namespace authorizer "$@"; }

trap 'k delete pod psql --ignore-not-found --wait=false --request-timeout=10s >/dev/null 2>&1 || true' EXIT
k delete pod psql --ignore-not-found --timeout=60s >/dev/null
k apply -f psql-pod.yaml >/dev/null
k wait --for=condition=Ready pod/psql --timeout=300s >/dev/null

# DB_URL is a JDBC URL. psql takes the same address, but not the options that only the Java driver knows
# shellcheck disable=SC2016 # expands inside the pod
k exec -i psql -- sh -c '
  option() { printf %s "$DB_URL" | sed -n "s/.*[?&]$1=\([^&]*\).*/\1/p"; }
  address=${DB_URL#jdbc:}
  export PGUSER="$DB_USER" PGPASSWORD="$DB_PASSWORD" PGCONNECT_TIMEOUT=10
  export PGSSLMODE="$(option sslmode)" PGSSLROOTCERT="$(option sslrootcert)"
  [ -n "$PGSSLMODE" ] || unset PGSSLMODE
  [ -n "$PGSSLROOTCERT" ] || unset PGSSLROOTCERT
  exec psql --no-psqlrc --quiet --set ON_ERROR_STOP=1 --dbname "${address%%\?*}" "$@"
' psql "$@"
