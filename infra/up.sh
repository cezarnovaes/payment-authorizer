#!/usr/bin/env bash
# Creates the environment and deploys the application. Safe to run again after a failure.
# Usage: AWS_PROFILE=... [AWS_REGION=...] infra/up.sh [--yes]
set -euo pipefail
# shellcheck source=lib.sh
. "$(dirname "$0")/lib.sh"

[ $# -eq 0 ] || [ "$*" = --yes ] || die 'usage: infra/up.sh [--yes]'

need aws terraform kubectl docker git curl
docker info >/dev/null 2>&1 || die 'Docker is not running'
[ -f ../Dockerfile ] || die 'there is no Dockerfile'
commit=$(git rev-parse --short=12 HEAD 2>/dev/null) || die 'commit first: the image is tagged with the commit'
[ -z "$(git status --porcelain)" ] || commit=$commit-dirty-$(date +%Y%m%d%H%M%S)

identify
my_ip=$(curl -fsS --max-time 10 https://checkip.amazonaws.com | tr -d '\r\n')
[[ $my_ip =~ ^[0-9]+(\.[0-9]+){3}$ ]] || die "unexpected public address: $my_ip"

cat <<TEXT
Image:   $commit
Access:  the Kubernetes API accepts only $my_ip

Cost: about \$1.50 per hour with the default sizes in us-east-1 or us-east-2 (see infra/README.md),
billed until infra/down.sh finishes.
TEXT

# Running On-Demand Standard instances. New accounts start low, and pods would wait for ever.
quota=$(awst service-quotas get-service-quota --service-code ec2 --quota-code L-1216C47A --query Quota.Value || echo unknown)
echo "EC2 quota: $quota vCPUs (the load test needs about 16)"

[ "${1:-}" = --yes ] || confirm 'Create it?'

cat > "$session" <<TFVARS
# Written by up.sh, removed by down.sh. Never commit.
account_id        = "$account"
region            = "$AWS_REGION"
api_allowed_cidrs = ["$my_ip/32"]
TFVARS

say 'Building the image' # before anything is billed
docker build --platform linux/amd64 --tag "$name:$commit" ..

finish() {
  local status=$?
  [ -z "${registry:-}" ] || docker logout "$registry" >/dev/null 2>&1 || true
  [ $status -eq 0 ] || printf '\nFAILED. What was created is being billed: run up.sh again or down.sh.\n' >&2
}
trap finish EXIT

say 'Creating the infrastructure (15 to 20 minutes)'
terraform init
terraform apply -auto-approve

# One assignment per line: `set -e` ignores a failure inside a command's arguments.
repository=$(terraform output -raw image_repository)
db_host=$(terraform output -raw db_host)
db_name=$(terraform output -raw db_name)
db_user=$(terraform output -raw db_user)
db_secret=$(terraform output -raw db_secret_name)
oauth_issuer=$(terraform output -raw oauth_issuer)
token_url=$(terraform output -raw token_url)
issuer_id=$(terraform output -raw issuer_client_id)
issuer_secret=$(terraform output -raw issuer_client_secret)
merchant_id=$(terraform output -raw merchant_client_id)
merchant_secret=$(terraform output -raw merchant_client_secret)

say 'Pushing the image'
if awst ecr describe-images --repository-name "$name" --image-ids "imageTag=$commit" >/dev/null 2>&1; then
  echo 'Already there.' # tags are immutable: a second push would be refused
else
  registry=${repository%%/*}
  aws ecr get-login-password | tr -d '\r\n' | docker login --username AWS --password-stdin "$registry" >/dev/null
  docker tag "$name:$commit" "$repository:$commit"
  docker push --quiet "$repository:$commit" >/dev/null
fi

say 'Connecting to the cluster'
aws eks update-kubeconfig --name "$name" --kubeconfig "$KUBECONFIG" >/dev/null
chmod 600 kubeconfig
for attempt in {1..12}; do # a new access entry takes a few seconds to work
  kubectl get namespaces >/dev/null 2>&1 && break
  [ "$attempt" -lt 12 ] || kubectl get namespaces >/dev/null
  sleep 5
done

say 'Creating the secrets'
mkdir -p .deploy
kubectl apply -f ../k8s/base/namespace.yaml

curl -fsS --max-time 30 -o .deploy/bundle.pem \
  "https://truststore.pki.rds.amazonaws.com/$AWS_REGION/$AWS_REGION-bundle.pem"
kubectl create configmap rds-ca --namespace authorizer --from-file=.deploy/bundle.pem --dry-run=client -o yaml |
  kubectl apply -f -

# secret NAME KEY VALUE [KEY VALUE]... Values go through stdin: a process argument is visible to
# every user of the machine. Server-side apply keeps them out of the last-applied annotation.
secret() {
  local secret_name=$1
  shift
  {
    printf 'apiVersion: v1\nkind: Secret\nmetadata:\n  name: %s\n  namespace: authorizer\nstringData:\n' "$secret_name"
    printf '  %s: "%s"\n' "$@"
  } | kubectl apply --server-side --force-conflicts -f -
}

# Without socketTimeout, a connection to the old primary hangs for minutes after a failover.
db_url="jdbc:postgresql://$db_host:5432/$db_name?sslmode=verify-full&sslrootcert=/etc/rds-ca/bundle.pem"
db_url+='&connectTimeout=5&socketTimeout=10&tcpKeepAlive=true'
db_password=$(awst secretsmanager get-secret-value --secret-id "$db_secret" --query SecretString)

secret authorizer-db DB_URL "$db_url" DB_USER "$db_user" DB_PASSWORD "$db_password"
secret authorizer-oauth OAUTH_ISSUER "$oauth_issuer" OAUTH_JWKS_URI "$oauth_issuer/.well-known/jwks.json"
secret load-oauth TOKEN_URL "$token_url" \
  ISSUER_CLIENT_ID "$issuer_id" ISSUER_CLIENT_SECRET "$issuer_secret" \
  MERCHANT_CLIENT_ID "$merchant_id" MERCHANT_CLIENT_SECRET "$merchant_secret"

say 'Deploying'
# An overlay on the overlay, so that no tracked file changes.
cat > .deploy/kustomization.yaml <<YAML
apiVersion: kustomize.config.k8s.io/v1beta1
kind: Kustomization
resources:
  - ../../k8s/overlays/aws
images:
  - name: authorizer
    newName: $repository
    newTag: $commit
YAML
kubectl apply -k .deploy
if ! kubectl rollout status deployment/authorizer --namespace authorizer --timeout=10m; then
  kubectl get pods --namespace authorizer -o wide >&2
  kubectl get events --namespace authorizer --sort-by=.lastTimestamp | tail -n 20 >&2
  exit 1
fi

cat <<TEXT

Ready. To use kubectl:
  export KUBECONFIG='$KUBECONFIG' AWS_REGION=$AWS_REGION
To force a database failover:
  aws rds reboot-db-instance --db-instance-identifier $name --force-failover
It is being billed. When finished: infra/down.sh
TEXT
