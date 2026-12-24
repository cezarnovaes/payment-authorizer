package com.cezar.authorizer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class StrictInputTest extends IntegrationTest {

    @ParameterizedTest(name = "amount {0} is not accepted")
    @ValueSource(strings = {"25.5", "25.0", "1e3", "\"2500\"", "0", "-1", "1000000000001", "9223372036854775808",
            "18446744073709551617", "true", "null", "[1]"})
    void amountsMustBePositiveIntegersWithinTheLimit(String amount) {
        var account = shop().account(10_000);
        var id = shop().hold(account, 5_000);
        shop().capture(id, 1_000).expect(200);
        var body = "{\"amount\":" + amount + "}";

        shop().post("/v1/authorizations", Api.newKey(),
                        "{\"accountId\":\"%s\",\"amount\":%s,\"currency\":\"USD\",\"reference\":\"r\"}"
                                .formatted(account, amount))
                .expectError(400, "invalid_request");
        shop().post("/v1/authorizations/" + id + "/captures", Api.newKey(), body).expectError(400, "invalid_request");
        shop().post("/v1/authorizations/" + id + "/refunds", Api.newKey(), body).expectError(400, "invalid_request");

        shop().expectAccount(account, 9_000, 4_000);
    }

    @ParameterizedTest(name = "openingBalance {0} is not accepted")
    @ValueSource(strings = {"10.5", "\"100\"", "-1", "1000000000000001", "99999999999999999999", "null"})
    void openingBalancesMustBeIntegersWithinTheLimit(String balance) {
        shop().post("/v1/accounts", Api.newKey(), "{\"currency\":\"USD\",\"openingBalance\":" + balance + "}")
                .expectError(400, "invalid_request");
    }

    @Test
    void theLargestAmountsAreAccepted() {
        var account = shop().account(1_000_000_000_000_000L);

        shop().hold(account, 1_000_000_000_000L);

        shop().expectAccount(account, 1_000_000_000_000_000L, 1_000_000_000_000L);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"currency\":\"usd\",\"openingBalance\":1}",
            "{\"currency\":\"USDX\",\"openingBalance\":1}",
            "{\"openingBalance\":1}",
            "{\"currency\":\"USD\"}",
            "{\"currency\":\"USD\",\"openingBalance\":1,\"held\":0}",
            "{\"currency\":\"USD\",\"openingBalance\":1",
            "[]",
            ""})
    void malformedAccountBodiesAreRefused(String body) {
        shop().post("/v1/accounts", Api.newKey(), body).expectError(400, "invalid_request");
    }

    @Test
    void malformedAuthorizationBodiesAreRefused() {
        var account = shop().account(10_000);
        var valid = Api.authorizationBody(account, 100);
        var bodies = new String[] {
                valid.replace("order-1", ""),
                valid.replace("order-1", "r".repeat(101)),
                valid.replace("\"order-1\"", "null"),
                valid.replace("order-1", "a\\u0000b"),
                valid.replace("USD", "usd"),
                valid.replace(account, "not-a-uuid"),
                valid.replace("}", ",\"captured\":100}"),
                "{\"amount\":100,\"currency\":\"USD\",\"reference\":\"r\"}",
                null};

        for (var body : bodies) {
            shop().post("/v1/authorizations", Api.newKey(), body).expectError(400, "invalid_request");
        }
        shop().post("/v1/authorizations", Api.newKey(), valid.replace("order-1", "r".repeat(100))).expect(201);
        shop().expectAccount(account, 10_000, 100);
    }

    @Test
    void unknownPropertiesAreRefusedOnCaptureAndRefund() {
        var account = shop().account(1_000);
        var id = shop().hold(account, 500);
        var body = "{\"amount\":100,\"final\":true}";

        shop().post("/v1/authorizations/" + id + "/captures", Api.newKey(), body).expectError(400, "invalid_request");
        shop().post("/v1/authorizations/" + id + "/refunds", Api.newKey(), body).expectError(400, "invalid_request");

        shop().expectAccount(account, 1_000, 500);
    }

    @Test
    void everyPostNeedsAWellFormedIdempotencyKey() {
        var account = shop().account(1_000);
        var id = shop().hold(account, 500);
        var posts = new String[][] {
                {"/v1/accounts", Api.accountBody("USD", 1)},
                {"/v1/authorizations", Api.authorizationBody(account, 1)},
                {"/v1/authorizations/" + id + "/captures", Api.amountBody(1)},
                {"/v1/authorizations/" + id + "/void", null},
                {"/v1/authorizations/" + id + "/refunds", Api.amountBody(1)}};

        for (var post : posts) {
            shop().post(post[0], null, post[1]).expectError(400, "invalid_request");
            shop().post(post[0], "k".repeat(101), post[1]).expectError(400, "invalid_request");
            shop().post(post[0], "two words", post[1]).expectError(400, "invalid_request");
        }
        shop().expectAccount(account, 1_000, 500);
        shop().post("/v1/accounts", Api.newKey() + "k".repeat(64), Api.accountBody("USD", 0)).expect(201);
    }
}
