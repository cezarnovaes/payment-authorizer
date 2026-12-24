# AWS environment

**Validated, never applied.** The scripts were exercised with fake tools, and CI validates the Terraform, but nothing here has run against AWS yet.

Terraform and two scripts. The environment is meant to live for hours: create it, run the load test while pods, nodes and the database fail, record the results, destroy it.

## What it creates

- **Network:** a VPC in three zones, private subnets for nodes and database, one NAT gateway. The application has no public endpoint and no load balancer; the load test runs inside the cluster.
- **EKS 1.37, Auto Mode:** the API accepts only your address. Secrets are encrypted with a KMS key, and audit logs are kept for three days.
- **RDS PostgreSQL 18, Multi-AZ:** encrypted, TLS required, reachable only from the cluster.
- **Cognito:** a user pool with two machine clients, issuer (`authorizer/accounts`) and merchant (`authorizer/payments`).
- **The rest:** an ECR repository, the database password in Secrets Manager, and three CloudWatch alarms (database CPU, connections and storage).

Every resource Terraform creates has the tag `Project=payment-authorizer`. What Auto Mode creates (nodes and their disks) has `eks:eks-cluster-name=payment-authorizer`. `down.sh` looks for both.

## Up and down

You need the AWS CLI v2, Terraform 1.11 or later, kubectl, Docker (running), Git and Bash. Git Bash works. Commit first: the image is tagged with the commit.

```bash
export AWS_PROFILE=your-profile   # required; the scripts refuse the default profile
infra/up.sh                       # shows account, region and cost, then asks
infra/down.sh                     # destroys, then checks that nothing billable is left
```

Both accept `--yes` and can be run again after a failure. The region is `AWS_REGION`, or else the one in your profile. To change sizes, copy `example.tfvars` to `terraform.tfvars`. If your address changes, run `up.sh` again.

`up.sh` writes `infra/kubeconfig` and leaves `~/.kube` alone. `down.sh` exits with an error and a list if anything is still billed.

## Cost

us-east-1, on demand, from the AWS price list on 2026-12-24. In us-east-2 the database and the nodes cost the same.

| Item | USD per hour |
|---|---|
| RDS db.m8g.xlarge, Multi-AZ | 0.672 |
| RDS storage, 400 GB gp3, Multi-AZ ($0.23 per GB-month) | 0.126 |
| EKS control plane | 0.100 |
| Three c6a.xlarge nodes ($0.153 each) | 0.459 |
| Auto Mode fee on those nodes ($0.01836 each) | 0.055 |
| Node disks | about 0.03 |
| NAT gateway and its public address | 0.050 |
| KMS key, secret and alarms | 0.002 |
| **Total** | **about 1.50** |

The nodes are an assumption: Auto Mode chooses type and number from what the pods request.

Usage adds little: $0.045 per GB through the NAT gateway, $0.01 per GB in each direction between zones, $0.50 per GB of audit log, and **$0.00225 per Cognito token**. Machine tokens have no free tier, so a client must reuse its token. They last four hours here; one token per request at 1,000 requests per second would cost $8,100 per hour.

## Decisions

- **One NAT gateway.** It carries image pulls, tokens and Cognito's public keys. Payments travel between pods and database and never use it. Production would have one per zone, so that a zone failure does not stop new nodes from starting.
- **400 GB of storage for a small database.** From 400 GB on, RDS gives gp3 12,000 IOPS instead of 3,000. For $0.13 per hour, the test measures the application and not the disk.
- **db.m8g.xlarge** is an estimate for 1,000 to 2,000 authorizations per second. The CPU alarm says if it is too small.
- **The password is not in the Terraform state.** It is generated in memory and passed through write-only arguments. The Cognito client secrets are in the state, because the provider offers no alternative.
- **Local state.** One person creates and destroys this from one machine. The state is gitignored; do not lose it before `down.sh`.
- **One account per environment.** `up.sh` records the account, and Terraform refuses any other. Destroying with the wrong credentials would otherwise empty the state and leave everything running.
- **No deletion protection and no final snapshot.** The data is synthetic and must not outlive the test. Production needs both.
- **`socketTimeout=10` in the JDBC URL.** Without it, connections to the old primary hang for minutes after a failover.
