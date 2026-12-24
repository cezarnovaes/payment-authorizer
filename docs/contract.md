# API contract

Java 25, Spring Boot 4.2, PostgreSQL 18. JSON, camelCase. Money is an integer in minor units (cents).
Schema: `src/main/resources/db/migration/V1__authorizer.sql`.

**Out of scope on purpose:** shop, orders, webhooks, outbox, Kafka, panels, card numbers (PAN never enters the system).

## Security

OAuth2 client credentials. The service is only a resource server: it validates JWT signature, issuer and expiry.
Issuer: Cognito in the AWS environment, `ghcr.io/navikt/mock-oauth2-server` locally and in CI. No sessions, no CSRF, no login.

- The caller is the `client_id` claim (required; a token without it is 401). It is the merchant, and the owner of idempotency keys.
- Scopes come in the space-separated `scope` claim: `authorizer/accounts` and `authorizer/payments`.
- Missing/invalid token: 401. Wrong scope: 403. An authorization of another merchant: 404.

## Endpoints

Every POST requires `Idempotency-Key` (1 to 100 visible ASCII characters).

| Method and path | Scope | Body | Success |
|---|---|---|---|
| `POST /v1/accounts` | accounts | `{"currency":"USD","openingBalance":100000}` | 201 Account |
| `GET /v1/accounts/{id}` | accounts | | 200 Account |
| `POST /v1/authorizations` | payments | `{"accountId":"...","amount":2500,"currency":"USD","reference":"order-1"}` | 201 Authorization (AUTHORIZED **or DECLINED**) |
| `GET /v1/authorizations/{id}` | payments | | 200 Authorization |
| `POST /v1/authorizations/{id}/captures` | payments | `{"amount":1000}` | 200 Authorization |
| `POST /v1/authorizations/{id}/void` | payments | none | 200 Authorization |
| `POST /v1/authorizations/{id}/refunds` | payments | `{"amount":500}` | 200 Authorization |

Account: `{"id","currency","balance","held","available","createdAt"}`, `available = balance - held`.

Authorization: `{"id","accountId","reference","currency","amount","captured","released","refunded","held","status","declineReason","expiresAt","createdAt"}`,
`held = amount - captured - released` (0 when DECLINED). `declineReason` is null unless DECLINED. All keys always present.

Limits: `amount` 1 to 1,000,000,000,000; `openingBalance` 0 to 1,000,000,000,000,000; `reference` 1 to 100 characters; `currency` `^[A-Z]{3}$`.
Unknown JSON properties are rejected (400). A float or a string is not an amount (400).

## Rules

| Operation | account.balance | account.held | authorization |
|---|---|---|---|
| authorize | | +amount | AUTHORIZED, `expiresAt = now + authorizer.hold-duration` (default 7d) |
| capture n | -n | -n | captured += n; CAPTURED when nothing is held any more |
| void | | -held | released += held; VOIDED if captured = 0, otherwise CAPTURED |
| expire | | -held | released += held; EXPIRED if captured = 0, otherwise CAPTURED |
| refund n | +n | | refunded += n; status does not change |

- Authorize does check-and-hold in ONE conditional `UPDATE accounts ... WHERE balance - held >= :amount`. Not enough: DECLINED, `INSUFFICIENT_FUNDS`, stored, no ledger entry.
- Several partial captures are allowed. Refund is allowed whenever `captured - refunded >= n`, whatever the status.
- Lock order is always authorization row, then account row.
- Every balance/held change writes one ledger entry in the same transaction (OPENING, HOLD, CAPTURE, VOID, EXPIRY, REFUND).
- The database clock is the only clock. Capture or void after `expires_at` is refused even if the expiry job has not run yet: `authorization_expired` before it runs, `authorization_closed` after.
- Expiry job (`authorizer.expiry-interval`, default 5s) runs in every replica: one transaction per authorization, `FOR UPDATE SKIP LOCKED`, loops until none is due.

## Idempotency

`INSERT ... ON CONFLICT DO NOTHING` into `idempotency_keys` is the first statement of the operation's transaction, and storing status and body is the last.
Same key + same method, path and body: same status and byte-identical body, plus header `Idempotency-Replayed: true`.
Same key + different request: 422 `idempotency_key_reused`. Errors (4xx/5xx) roll back and are not stored, so the key stays usable; a decline is an answer, not an error, and is stored.
Keys are deleted after 24 h (`authorizer.idempotency-retention`), in batches.

## Errors

`application/problem+json` (RFC 9457) with an extra `code`:

| Status | code |
|---|---|
| 400 | `invalid_request` (also a missing or bad Idempotency-Key, a body over 8 KB, and any body on void) |
| 405 | `invalid_request` |
| 401 / 403 | `unauthorized` / `forbidden` |
| 404 | `not_found` (unknown account on authorize is 404 too) |
| 409 | `authorization_closed` (capture/void when not AUTHORIZED), `authorization_expired` |
| 422 | `amount_exceeds_held`, `amount_exceeds_captured`, `currency_mismatch`, `idempotency_key_reused` |
| 503 | `try_again` + `Retry-After: 1` (lock timeout, pool exhausted, database or the issuer's keys unavailable) |
| 500 | `internal_error` |

## Runtime

- App port 8080. Management port 8081: `/actuator/health/liveness`, `/actuator/health/readiness`, `/actuator/prometheus`, unauthenticated, never exposed outside the cluster.
- Environment: `DB_URL` (JDBC), `DB_USER`, `DB_PASSWORD`, `OAUTH_ISSUER`, `OAUTH_JWKS_URI`, `DB_POOL_SIZE` (default 10), `AUTHORIZER_HOLD_DURATION`, `AUTHORIZER_EXPIRY_INTERVAL`.
- `OAUTH_ISSUER` is compared with `iss`; keys come from `OAUTH_JWKS_URI`, fetched lazily, so the app starts without the issuer.
- Flyway runs at start-up. Graceful shutdown, 20 s.
- Metrics: `authorizer_operations_total{operation,outcome}`, `authorizer_expiry_overdue_seconds` (age of the oldest hold past its deadline, 0 when none).
- Logs: JSON (`logging.structured.format.console: ecs`), never tokens, never bodies.
