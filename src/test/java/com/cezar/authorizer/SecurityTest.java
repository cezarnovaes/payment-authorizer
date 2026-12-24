package com.cezar.authorizer;

import java.time.Instant;
import java.util.Date;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SecurityTest extends IntegrationTest {

    @Test
    void requestsWithoutATrustworthyTokenAreUnauthorized() {
        var account = shop().account(1_000);
        var bad = Map.of(
                "expired", Tokens.custom(c -> c.claim("client_id", "shop-a")
                        .expirationTime(Date.from(Instant.now().minusSeconds(600)))),
                "no expiry", Tokens.custom(c -> c.claim("client_id", "shop-a").expirationTime(null)),
                "wrong issuer", Tokens.custom(c -> c.claim("client_id", "shop-a").issuer("http://evil.test")),
                "wrong signature", Tokens.forged("shop-a"),
                "no client_id", Tokens.custom(c -> {
                }),
                "not a JWT", "garbage");

        bad.forEach((why, token) -> {
            withToken(token).get("/v1/accounts/" + account).expectError(401, "unauthorized");
            withToken(token).authorize(account, 100).expectError(401, "unauthorized");
        });
        withToken(null).get("/v1/accounts/" + account).expectError(401, "unauthorized");
        withToken(null).openAccount(1).expectError(401, "unauthorized");

        shop().expectAccount(account, 1_000, 0);
    }

    @Test
    void thePaymentsScopeCannotTouchAccounts() {
        var account = shop().account(1_000);
        var payments = withToken(Tokens.withScope("shop-a", "authorizer/payments"));

        payments.openAccount(1).expectError(403, "forbidden");
        payments.get("/v1/accounts/" + account).expectError(403, "forbidden");
        payments.authorize(account, 100).expect(201);
    }

    @Test
    void theAccountsScopeCannotMakePayments() {
        var account = shop().account(1_000);
        var id = shop().hold(account, 500);
        var accounts = withToken(Tokens.withScope("shop-a", "authorizer/accounts"));

        accounts.authorize(account, 100).expectError(403, "forbidden");
        accounts.authorization(id).expectError(403, "forbidden");
        accounts.capture(id, 100).expectError(403, "forbidden");
        accounts.voidHold(id).expectError(403, "forbidden");
        accounts.refund(id, 100).expectError(403, "forbidden");

        accounts.expectAccount(account, 1_000, 500);
    }
}
