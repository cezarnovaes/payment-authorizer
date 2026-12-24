#!/usr/bin/env bash
# Loads the authorizer while killing its pods, then audits every balance.
# Exits 0 only if the audit is all zeros and every operation got its answer.
#
# Usage: load/run.sh --context <kube context> --name <results name> [options]
#   --rate N         payments started per second (50)
#   --warmup S       seconds at full rate before measuring (20)
#   --duration S     seconds measured (60)
#   --kill-every S   kill a random ready app pod every S seconds, 0 for never (20). In kind with SIGKILL; elsewhere by
#                    force-deleting it, which still gives it up to 3 s to finish its requests
#   --trace yes      also save operations.csv.gz: when each operation started and ended. For up to about 40,000 payments
#   --at S COMMAND   also run COMMAND S seconds after the load starts; may be repeated. For a database failover, say
#   --accounts N     accounts with normal traffic (200)
#   --hot-accounts N accounts that share 20% of the payments (5)
#   --max-vus N      most payments in progress at once (300). An outage of S seconds needs about rate x S
#   --k6-cpu Q, --k6-memory Q   resources of the load generator (500m, 2Gi)
# Needs bash and kubectl. The app must be deployed, with the secrets authorizer-db and load-oauth.
set -euo pipefail
cd "$(dirname "$0")/.."
export MSYS_NO_PATHCONV=1 # Git Bash would rewrite arguments that look like paths

CONTEXT='' name='' rate=50 warmup=20 duration=60 kill_every=20 accounts=200 hot=5 vus=300 cpu=500m memory=2Gi trace=no
at_seconds=() at_commands=()
while [ $# -gt 0 ]; do
  case $1 in
    --context) CONTEXT=$2 ;;
    --name) name=$2 ;;
    --rate) rate=$2 ;;
    --warmup) warmup=$2 ;;
    --duration) duration=$2 ;;
    --kill-every) kill_every=$2 ;;
    --accounts) accounts=$2 ;;
    --hot-accounts) hot=$2 ;;
    --max-vus) vus=$2 ;;
    --trace) trace=$2 ;;
    --k6-cpu) cpu=$2 ;;
    --k6-memory) memory=$2 ;;
    --at) at_seconds+=("$2") at_commands+=("$3"); shift ;;
    *) sed -n '2,/^set /{/^#/p}' "$0" >&2; exit 2 ;;
  esac
  shift 2
done
[ -n "$CONTEXT" ] && [[ $name =~ ^[A-Za-z0-9._-]+$ ]] || { echo 'Give --context and --name (letters, digits, . _ -)' >&2; exit 2; }
export CONTEXT
k() { kubectl --context "$CONTEXT" --namespace authorizer "$@"; }

results=load/results/$name
[ ! -e "$results" ] || { echo "$results already exists: choose another name" >&2; exit 2; }
k rollout status deployment/authorizer --timeout=300s
mkdir -p "$results"
run=$name-$(date -u +%Y%m%d%H%M%S) # the prefix of every key and reference, so that runs never mix
events=$results/events.log
log() { echo "$(date -u +%H:%M:%S) $*" | tee -a "$events"; }

workers=()
stop() {
  [ ${#workers[@]} = 0 ] || kill "${workers[@]}" 2>/dev/null || true
  k delete job/load configmap/load-script configmap/load-settings --ignore-not-found --wait=false --request-timeout=10s >/dev/null 2>&1 || true
}
trap stop EXIT

{
  echo "date:        $(date -u +%Y-%m-%dT%H:%MZ)"
  echo "commit:      $(git rev-parse --verify --quiet HEAD || echo none)$([ -z "$(git status --porcelain -- src pom.xml Dockerfile k8s load/load.js 2>/dev/null)" ] || echo ' with local changes')"
  echo "command:     rate=$rate warmup=$warmup duration=$duration kill_every=$kill_every accounts=$accounts hot=$hot max_vus=$vus k6=$cpu/$memory"
  for i in "${!at_seconds[@]}"; do echo "at ${at_seconds[$i]}s:      ${at_commands[$i]}"; done
  echo; echo 'nodes:'
  k get nodes -o custom-columns='TYPE:.metadata.labels.node\.kubernetes\.io/instance-type,ZONE:.metadata.labels.topology\.kubernetes\.io/zone,CPU:.status.allocatable.cpu,MEMORY:.status.allocatable.memory,ARCH:.status.nodeInfo.architecture,KUBELET:.status.nodeInfo.kubeletVersion'
  echo; echo 'app:'
  k get deployment authorizer -o jsonpath='{.spec.replicas} replicas, {.spec.template.spec.containers[0].image}{"\n"}{.spec.template.spec.containers[0].resources}{"\n"}'
  echo; echo 'database:'
  load/psql.sh --no-align --tuples-only <<'SQL'
SELECT version();
SELECT name || ' = ' || current_setting(name) FROM pg_settings
WHERE name IN ('shared_buffers', 'max_connections', 'synchronous_commit', 'fsync', 'default_transaction_isolation');
SELECT count(*) || ' authorizations before the run' FROM authorizations;
SQL
} | tee "$results/environment.txt"

k delete job/load configmap/load-script configmap/load-settings --ignore-not-found >/dev/null
k create configmap load-script --from-file=load.js=load/load.js >/dev/null
k create configmap load-settings --from-literal=RUN="$run" --from-literal=RATE="$rate" --from-literal=WARMUP="$warmup" \
  --from-literal=DURATION="$duration" --from-literal=ACCOUNTS="$accounts" --from-literal=HOT_ACCOUNTS="$hot" --from-literal=MAX_VUS="$vus" --from-literal=TRACE="$trace" >/dev/null
# With one node there is nowhere else to put the client, so the rule that separates it goes away
one_node=$([ "$(k get nodes --no-headers | wc -l)" -gt 1 ] || echo '/BEGIN several nodes/,/END several nodes/d')
sed -e "s/__CPU__/$cpu/; s/__MEMORY__/$memory/" -e "$one_node" load/k6-job.yaml | k apply -f - >/dev/null

# Ends the script after 6 failures in a row: a cluster that is gone will not finish the load
unreachable=0
job_ended() {
  local state
  if state=$(k get job/load -o jsonpath='{.status.succeeded}{.status.failed}' --request-timeout=5s); then
    unreachable=0
    [ -n "$state" ]
  else
    unreachable=$((unreachable + 1))
    [ "$unreachable" -lt 6 ] || { log 'GIVING UP: the cluster does not answer'; exit 1; }
    return 1
  fi
}
until [[ $(k logs job/load --request-timeout=5s 2>/dev/null) == *'LOAD STARTED'* ]]; do
  ! job_ended || { k logs job/load --tail=30; echo 'The load test ended before it started' >&2; exit 1; }
  [ $((waited = ${waited:-0} + 1)) -lt 600 ] || { k describe pod -l app=load; echo 'The load test did not start' >&2; exit 1; }
  sleep 1
done
# kill_pod POD NODE CONTAINER. "kubectl delete --force" is gentler than it sounds: the kubelet still sends SIGTERM and
# waits 2 s, enough for the app to finish what it is doing. So in kind the process gets SIGKILL from the node first.
kill_pod() {
  local how='force-deleted, with up to 3 s to finish' code at
  at=$(date -u +%H:%M:%S.%3N)
  if [[ $CONTEXT == kind-* ]]; then
    docker exec "$2" crictl stop --timeout 0 "$3" >/dev/null || return
    code=$(docker exec "$2" crictl inspect --output go-template --template '{{.status.exitCode}}' "$3") || return
    [ "$code" = 137 ] || { log "$1 ended with exit code $code instead of 137"; return 1; }
    how='SIGKILL, exit code 137'
  fi
  # A new pod starts at once; the same one would wait longer after each crash
  k delete pod "$1" --grace-period=0 --force --wait=false >/dev/null 2>&1 || return
  log "killed $1 at $((SECONDS - start)) s ($at): $how"
}

start=$SECONDS
log "load started: $rate payments/s for $((warmup + duration)) s, the first $warmup s not measured"

if [ "$kill_every" -gt 0 ]; then
  while sleep "$kill_every" && [ $((SECONDS - start)) -lt $((warmup + duration)) ]; do
    pods=$(k get pods -l app=authorizer --request-timeout=5s -o jsonpath='{range .items[*]}{.status.containerStatuses[0].ready} {.metadata.name} {.spec.nodeName} {.status.containerStatuses[0].containerID}{"\n"}{end}') ||
      { log 'could not list the pods'; continue; }
    mapfile -t ready < <(grep '^true ' <<<"$pods" || true)
    [ ${#ready[@]} -gt 0 ] || { log 'nothing to kill: no app pod is ready'; continue; }
    read -r _ pod node container <<<"${ready[RANDOM % ${#ready[@]}]}"
    kill_pod "$pod" "$node" "${container#*://}" || log "could not kill $pod"
  done &
  workers+=($!)
fi
for i in "${!at_seconds[@]}"; do
  {
    sleep "${at_seconds[$i]}"
    log "running at $((SECONDS - start)) s: ${at_commands[$i]}"
    if bash -c "${at_commands[$i]}" >>"$events" 2>&1; then log 'command done'; else log 'COMMAND FAILED'; fi
  } &
  workers+=($!)
done

# Long after the last payment: k6 lets each operation in progress use its whole deadline
until job_ended; do
  [ $((SECONDS - start)) -lt $((warmup + duration + 700)) ] || { echo 'The load test did not end' >&2; exit 1; }
  sleep 2
done
log 'load ended'
k logs job/load --tail=-1 >"$results/k6.log"
sed -n '/^SUMMARY BEGIN$/,/^SUMMARY END$/{/^SUMMARY/d;p}' "$results/k6.log" >"$results/summary.json"
# Without the summary, what is left is the errors. The usual run has none, so no file
grep -E 'GIVEN UP|REFUSED|WRONG|abort' "$results/k6.log" | head -1000 >"$results/errors.log" || rm "$results/errors.log"
if [ "$trace" = yes ]; then
  { echo operation,start_ms,end_ms,attempts,replayed; sed -n 's/.*msg="TRACE \([^"]*\)".*/\1/p' "$results/k6.log" | tr ' ' '\n' | sort -t, -k2,2n; } |
    gzip -9 >"$results/operations.csv.gz"
fi
rm "$results/k6.log"
[ -s "$results/summary.json" ] || {
  why=$(k get pods -l app=load -o jsonpath='{.items[*].status.containerStatuses[0].state.terminated.reason}' || true)
  echo "The load generator left no summary. It ended with: ${why:-unknown} (OOMKilled means it needs more --k6-memory)" >&2
  exit 1
}

k rollout status deployment/authorizer --timeout=600s
{
  echo; echo 'app pods at the end:'
  k get pods -l app=authorizer -o custom-columns='POD:.metadata.name,RESTARTS:.status.containerStatuses[0].restartCount,STARTED:.status.startTime'
} >>"$results/environment.txt"

cat "$results/summary.json"
audit=0
load/audit.sh "$results" | tee "$results/audit.txt" || audit=$?

value() { sed -n "s/^  \"$1\": \([0-9-]*\),\{0,1\}$/\1/p" "$results/summary.json"; }
kills=$(grep -c ' killed ' "$events" || true)
problems=()
[ "$audit" = 0 ] || problems+=('the audit is not all zeros')
[ "$(value never_confirmed)" = 0 ] || problems+=("$(value never_confirmed) operations never confirmed")
[ "$(value operations_wrong)" = 0 ] || problems+=("$(value operations_wrong) answers with wrong numbers")
[ "$(value approved)" -gt 0 ] || problems+=('nothing was approved, so nothing was tested')
[ "$kill_every" = 0 ] || [ "$kills" -gt 0 ] || problems+=('no pod was killed')
# A connection that broke, or an answer that was lost and asked for again
[ "$kill_every" = 0 ] || [ $(($(value retries_network) + $(value replays))) -gt 0 ] || problems+=('the kills interrupted no request, so nothing was proven')
# A payment that never started would have been a slow one: without it, the latencies look better than they were
[ "$(value dropped_iterations)" = 0 ] || problems+=("$(value dropped_iterations) payments never started: raise --max-vus or lower --rate")
[ "$(grep -c ' command done$' "$events" || true)" = ${#at_seconds[@]} ] || problems+=('an --at command failed or did not finish')
{
  sed -n '/"authorizations"/s/ *"authorizations": \([0-9.]*\),/authorizations decided per second, approved or declined: \1/p' "$results/summary.json"
  echo "pods killed: $kills, interrupted attempts: $(value retries_network), lost answers recovered: $(value replays), 503 answers retried: $(value retries_503)"
  if [ ${#problems[@]} = 0 ]; then echo 'PASSED'; else printf 'FAILED: %s\n' "${problems[@]}"; fi
} | tee "$results/verdict.txt"
[ ${#problems[@]} = 0 ]
