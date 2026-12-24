#!/usr/bin/env bash
# Destroys the environment and proves that nothing billable is left. Safe to run again.
# Without a recorded environment it only does the final check.
# Usage: AWS_PROFILE=... infra/down.sh [--yes]
set -euo pipefail
# shellcheck source=lib.sh
. "$(dirname "$0")/lib.sh"

[ $# -eq 0 ] || [ "$*" = --yes ] || die 'usage: infra/down.sh [--yes]'

need aws terraform kubectl
identify

if [ -f "$session" ]; then
  [ "${1:-}" = --yes ] || confirm 'Destroy everything, including the data?'

  # What pods created outside Terraform (volumes, load balancers) is removed by controllers that
  # run in the cluster, so the workloads go first.
  say 'Deleting the workloads'
  if [ -f kubeconfig ] && namespaces=$(kubectl get namespaces -o name --request-timeout=20s | tr -d '\r'); then
    for namespace in $namespaces; do
      case $namespace in
        namespace/default | namespace/kube-*) ;;
        *) kubectl delete "$namespace" --timeout=5m || echo "WARNING: $namespace was not deleted" >&2 ;;
      esac
    done
  else
    echo 'WARNING: no access to the cluster (did your address change?). The final check covers what it leaves.' >&2
  fi

  say 'Destroying the infrastructure (10 to 20 minutes)'
  terraform init
  terraform destroy -auto-approve

  # EKS can deliver its last audit lines after Terraform deleted the group, which recreates it
  # without a retention.
  aws logs delete-log-group --log-group-name "/aws/eks/$name/cluster" 2>/dev/null || true
elif [ -s terraform.tfstate ] && [ -n "$(terraform state list)" ]; then
  die "$session is missing but the state is not empty. Restore the file: it says which account to destroy"
fi

# state ARN: prints the state or name of a billable resource; nothing, or a NotFound error, when it is gone.
state() {
  local id=${1##*[:/]}
  case $1 in
    *:natgateway/*) awst ec2 describe-nat-gateways --nat-gateway-ids "$id" --query 'NatGateways[].State' ;;
    *:elastic-ip/*) awst ec2 describe-addresses --allocation-ids "$id" --query 'Addresses[].PublicIp' ;;
    *:instance/i-*) awst ec2 describe-instances --instance-ids "$id" --query 'Reservations[].Instances[].State.Name' ;;
    *:volume/*) awst ec2 describe-volumes --volume-ids "$id" --query 'Volumes[].State' ;;
    *:loadbalancer/*) awst elbv2 describe-load-balancers --load-balancer-arns "$1" --query 'LoadBalancers[].State.Code' ;;
    *:rds:*:db:*) awst rds describe-db-instances --db-instance-identifier "$id" --query 'DBInstances[].DBInstanceStatus' ;;
    *:rds:*:snapshot:*) awst rds describe-db-snapshots --db-snapshot-identifier "${1#*:snapshot:}" --query 'DBSnapshots[].Status' ;;
    *:auto-backup:*) awst rds describe-db-instance-automated-backups --db-instance-automated-backups-arn "$1" --query 'DBInstanceAutomatedBackups[].Status' ;;
    *:eks:*:cluster/*) awst eks describe-cluster --name "$id" --query cluster.status ;;
    *:secretsmanager:*) awst secretsmanager describe-secret --secret-id "$1" --query Name ;;
    *:kms:*:key/*) awst kms describe-key --key-id "$1" --query KeyMetadata.KeyState ;;
    *:ecr:*) awst ecr describe-repositories --repository-names "$id" --query 'repositories[].repositoryName' ;;
    *:userpool/*) awst cognito-idp describe-user-pool --user-pool-id "$id" --query UserPool.Name ;;
    *:alarm:*) awst cloudwatch describe-alarms --alarm-names "$id" --query 'MetricAlarms[].StateValue' ;;
    *:log-group:*)
      id=${1#*:log-group:}
      awst logs describe-log-groups --log-group-name-prefix "${id%:\*}" --query 'logGroups[].logGroupName'
      ;;
    *) echo 'unknown type' ;;
  esac
}

# Fills billable and free with what still exists.
find_leftovers() {
  local filter found arn now
  billable=() free=()

  # The tagging API keeps listing resources for hours after they are deleted, so each one is
  # looked up. The second tag is the one Auto Mode puts on what it creates.
  for filter in "Key=Project,Values=$name" "Key=eks:eks-cluster-name,Values=$name"; do
    found=$(awst resourcegroupstaggingapi get-resources --tag-filters "$filter" \
      --query 'ResourceTagMappingList[].[ResourceARN]')
    while read -r arn; do
      case $arn in
        '' | None) continue ;;
        *:iam:* | *:vpc/* | *:subnet/* | *:route-table/* | *:internet-gateway/* | *:security-group/* | \
          *:security-group-rule/* | *:vpc-endpoint/* | *:network-interface/* | *:launch-template/* | *:fleet/* | \
          *:rds:*:subgrp:* | *:rds:*:pg:* | *:eks:*:access-entry/* | *:targetgroup/*)
          free+=("$arn")
          continue
          ;;
      esac
      if now=$(state "$arn" 2>&1); then
        case $now in '' | None | deleted | terminated | PendingDeletion) continue ;; esac
      elif [[ $now == *NotFound* ]]; then
        continue
      fi
      billable+=("$arn ($now)")
    done <<<"$found"
  done

  # EC2 hides what Auto Mode created unless asked, although it is billed.
  local mine="Name=tag:eks:eks-cluster-name,Values=$name"
  found=$(awst ec2 describe-instances --include-managed-resources \
    --filters "$mine" 'Name=instance-state-name,Values=pending,running,shutting-down,stopping,stopped' \
    --query 'Reservations[].Instances[].[InstanceId]')
  found+=$'\n'$(awst ec2 describe-volumes --include-managed-resources --filters "$mine" --query 'Volumes[].[VolumeId]')
  # A snapshot taken by hand during the test survives the database.
  found+=$'\n'$(awst rds describe-db-snapshots --snapshot-type manual \
    --query "DBSnapshots[?DBInstanceIdentifier=='$name'].[DBSnapshotArn]")
  while read -r arn; do
    [ -z "$arn" ] || [ "$arn" = None ] || billable+=("$arn")
  done <<<"$found"
}

say 'Looking for leftovers'
for attempt in {1..6}; do # nodes and network cards take a moment to disappear
  find_leftovers
  [ ${#billable[@]} -gt 0 ] && [ "$attempt" -lt 6 ] || break
  echo "${#billable[@]} still there, checking again in 20 s"
  sleep 20
done

if [ ${#free[@]} -gt 0 ]; then
  echo 'Still listed by tag, but free (the list lags behind deletions by hours):'
  printf '  %s\n' "${free[@]}"
fi
if [ ${#billable[@]} -gt 0 ]; then
  printf '\n!!! STILL BILLED IN %s !!!\n' "$AWS_REGION" >&2
  printf '  %s\n' "${billable[@]}" >&2
  die 'delete these by hand, or run down.sh again'
fi

rm -rf "$session" kubeconfig .deploy
printf '\nDestroyed. Nothing billable is left.\n'
