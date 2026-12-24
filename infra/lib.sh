# shellcheck shell=bash disable=SC2034
# Shared by up.sh and down.sh. Leaves the caller in infra/.

cd "$(dirname "${BASH_SOURCE[0]}")" || exit
# C:/... in Git Bash, /... elsewhere. Every path given to a tool is this or relative, so the
# automatic conversion can stay off: it would mangle names such as /aws/eks/... .
infra=$(pwd -W 2>/dev/null || pwd)
export MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*'
export AWS_PAGER='' TF_INPUT=0
export KUBECONFIG=$infra/kubeconfig # never ~/.kube/config

name=payment-authorizer
session=session.auto.tfvars

say() { printf '\n== %s\n' "$*"; }
die() {
  printf 'ERROR: %s\n' "$*" >&2
  exit 1
}

need() {
  local tool
  for tool in "$@"; do
    command -v "$tool" >/dev/null || die "$tool is not on the PATH"
  done
}

# The AWS CLI ends lines with CR on Windows.
awst() { aws "$@" --output text | tr -d '\r'; }

recorded() { sed -n "s/^$1 *= *\"\(.*\)\"/\1/p" "$session"; }

# Sets account, caller and AWS_REGION. Refuses the default profile, which may belong to something else.
identify() {
  [ -n "${AWS_PROFILE:-}${AWS_ACCESS_KEY_ID:-}" ] || die 'set AWS_PROFILE: this script does not use the default profile'
  local identity
  identity=$(awst sts get-caller-identity --query '[Account,Arn]') || die 'AWS refused the credentials'
  read -r account caller <<<"$identity"
  [[ $caller != *:root ]] || die 'use an IAM role or user: EKS gives no access to the root user'

  if [ -f "$session" ]; then
    [ "$(recorded account_id)" = "$account" ] || die "this environment was created in another account. Use its credentials"
    AWS_REGION=$(recorded region)
  fi
  # Some accounts refuse every region but their own, so the profile's region comes before any default
  AWS_REGION=${AWS_REGION:-$(aws configure get region | tr -d '\r' || true)}
  export AWS_REGION=${AWS_REGION:-us-east-1}
  printf 'Account: %s\nCaller:  %s\nRegion:  %s\n' "$account" "$caller" "$AWS_REGION"
}

confirm() {
  local answer
  read -r -p "$1 Type yes to continue: " answer
  [ "$answer" = yes ] || die 'cancelled'
}
