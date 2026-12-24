# Payment Authorizer

[![CI](https://github.com/cezarnovaes/payment-authorizer/actions/workflows/ci.yml/badge.svg)](https://github.com/cezarnovaes/payment-authorizer/actions/workflows/ci.yml)

*[Leia em português](README.pt-BR.md)*

The service that answers "is there money for this?" It holds an amount on an account, then captures, voids, refunds or
expires that hold. It is built around one question: **does every cent still add up when servers die in the middle of a payment?**

> **59,009 operations at 100 authorizations per second, while 12 servers were killed with SIGKILL: every operation got its answer, and not one cent was off.**

**Java 25 · Spring Boot 4 · PostgreSQL 18 · OAuth2 · Kubernetes · Terraform for AWS (EKS, RDS, Cognito) · k6**

> **Where it has run:** the load test runs in a real Kubernetes cluster ([kind](https://kind.sigs.k8s.io/)) on GitHub Actions, on every push.
> The AWS environment in [`infra/`](infra) is validated in CI but **has never been applied**, because it costs about $1.50 per hour.

## Run it

You need Docker.

```bash
git clone https://github.com/cezarnovaes/payment-authorizer.git
cd payment-authorizer
docker compose up --build --wait
```

```bash
token=$(curl -s http://localhost:8089/default/token -d grant_type=client_credentials -d client_id=shop -d client_secret=any \
  -d "scope=authorizer/accounts authorizer/payments" | sed -n 's/.*"access_token" *: *"\([^"]*\)".*/\1/p')

post() { curl -s -X POST "http://localhost:8080/v1/$1" -H "Authorization: Bearer $token" -H "Content-Type: application/json" -H "Idempotency-Key: $2" ${3:+-d "$3"}; echo; }
id() { sed 's/{"id":"\([^"]*\)".*/\1/'; }

account=$(post accounts key-1 '{"currency":"USD","openingBalance":10000}' | id)
payment=$(post authorizations key-2 "{\"accountId\":\"$account\",\"amount\":2500,\"currency\":\"USD\",\"reference\":\"order-1\"}" | id)
post "authorizations/$payment/captures" key-3 '{"amount":1000}'   # take part of it
post "authorizations/$payment/captures" key-3 '{"amount":1000}'   # a retry: same answer, money taken once
post "authorizations/$payment/void" key-4                         # give the rest back
```

Stop it with `docker compose down -v`. All endpoints, rules and errors: [docs/contract.md](docs/contract.md).

## How it stays correct

```mermaid
flowchart LR
    merchant([Merchant]) -- "1. client credentials" --> issuer[Token issuer<br>Cognito or a local stand-in]
    merchant -- "2. token + Idempotency-Key" --> a1 & a2 & a3
    subgraph k8s [Kubernetes]
        a1[authorizer]
        a2[authorizer]
        a3[authorizer]
    end
    a1 & a2 & a3 -- "one transaction:<br>key, hold, ledger, answer" --> pg[(PostgreSQL)]
```

| What goes wrong | What prevents it |
|---|---|
| Two payments spend the same money | The check and the hold are one conditional `UPDATE`; a `CHECK` constraint backs it up |
| A server dies halfway | Key, money, ledger and answer are one transaction: all of it exists, or none of it |
| The answer is lost and the client asks again | Same `Idempotency-Key`: the stored answer comes back, byte for byte. Copies sent together wait for the first |
| Capture, void and expiry race for the same hold | Everybody locks the authorization first and the account second, so one wins and nobody deadlocks |
| Three replicas expire holds at once | `FOR UPDATE SKIP LOCKED`: each takes different ones, with no leader to elect |
| Server clocks disagree | Only the database clock is used, and a test fails the build if the code asks for another |
| A bug changes a balance anyway | Every change is also a row in an append-only ledger, and the audit adds it up |

Good places to start reading: [`Idempotency`](src/main/java/com/cezar/authorizer/Idempotency.java) and
[`Authorizations`](src/main/java/com/cezar/authorizer/Authorizations.java), about 200 lines each.

## The proof

[`load/run.sh`](load/run.sh) starts payments at a fixed rate and, meanwhile, sends SIGKILL to a random replica every few seconds: no warning, no graceful shutdown.
Clients retry with the same key, as real ones should. Then [`load/audit.sql`](load/audit.sql) makes 13 checks, and each must find zero errors:

- the database against itself: balances, holds and authorizations against the ledger, and no payment made twice;
- the database against the clients: every approval, decline, void and cent that a client was told about is stored, and nothing else.

The run also fails if any operation is left without an answer, if a payment could not start on time, or if the kills interrupted nothing.

An audit that cannot fail proves nothing, so CI also [damages the database in nine ways](load/negative-check.sh) and expects the audit to notice each one.

Two four-minute runs on a GitHub Actions machine with 4 CPUs, shared by three replicas, PostgreSQL, the token issuer and the load generator.
A replica was killed every 20 seconds. Latency is what the client waited for an authorization, with every retry included:

| | 100 per second | 200 per second, overloaded |
|---|---|---|
| Operations confirmed | 59,009 of 59,009 | 76,867 of 76,867 |
| **Audit errors** | **0** | **0** |
| Servers killed | 12 | 12 |
| Attempts cut off by a kill or a timeout | 49 | 1,884 |
| Answers lost, then recovered by a retry | 0 | 23 |
| Authorizations decided per second, declines included | 100 | 129 |
| Latency p50 / p95 / p99 | 2.5 ms / 11 ms / 49 ms | 839 ms / 4.0 s / 7.0 s |
| Payments that could not start on time | 0 | 18,036 |
| Verdict | [passed](docs/results/100-per-second) | [failed](docs/results/200-per-second): too slow, but the money is right |

The second run is here on purpose: past its limit the service gets slow, and still does not lose money.
Times vary with the machine GitHub gives. [An earlier run](docs/results/100-per-second-earlier) at 100 per second also passed, but its p50 was 5 ms and its p99 was 628 ms.
At 40 per second, the rate CI uses on every push, p99 was between 17 and 109 ms in three runs.

To repeat it, fork the repository and run `gh workflow run ci.yml -f rate=100 -f duration=240`.
Add `-f trace=yes` to also save when each operation started and ended.

## Tests

```bash
./mvnw verify      # needs JDK 25 or newer, and a running Docker
```

The 65 tests mostly talk to the service over HTTP, with signed tokens and a real PostgreSQL. They include 200 simultaneous payments for a balance that fits 50,
captures racing voids and expiry, and random operations from many threads. After every single test, the ledger must add up.

## AWS

[`infra/`](infra) has Terraform for EKS, a Multi-AZ PostgreSQL, Cognito and a private network, plus a script that creates everything and
one that destroys it and checks that nothing is still billed. The service gets no public address. The database password never reaches the Terraform state.

## What it does not do

- **Card numbers.** They never enter the system, which keeps it out of most of PCI DSS. Something else must turn a card into an account.
- **Orders, webhooks and messaging.** My [order-service](https://github.com/cezarnovaes/order-service) covers those.
- **Fraud, chargebacks, currency conversion and settlement.**
- **One very busy account.** Payments on the same account wait for each other, so a single account has a ceiling. Splitting its balance would raise it.
- **Retries after 24 hours.** Keys are deleted then, and a repeated capture would count as a new one.

## License

[MIT](LICENSE)
