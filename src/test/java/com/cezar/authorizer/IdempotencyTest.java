package com.cezar.authorizer;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class IdempotencyTest extends IntegrationTest {

    @Test
    void repeatingAnyPostReplaysTheFirstAnswerByteForByte() {
        var account = shop().account(10_000);
        assertReplayed("/v1/accounts", Api.accountBody("USD", 500));
        var id = assertReplayed("/v1/authorizations", Api.authorizationBody(account, 3_000)).id();
        var path = "/v1/authorizations/" + id;
        assertReplayed(path + "/captures", Api.amountBody(1_000));
        assertReplayed(path + "/refunds", Api.amountBody(200));
        assertReplayed(path + "/void", null);

        shop().expectAccount(account, 9_200, 0);
        shop().authorization(id).expect(200).expectMoney("CAPTURED", 1_000, 2_000, 200);
    }

    private Api.Response assertReplayed(String path, String body) {
        var key = Api.newKey();
        var first = shop().post(path, key, body);
        var second = shop().post(path, key, body);
        assertThat(first.status()).as(first.body()).isIn(200, 201);
        assertThat(first.replayed()).isFalse();
        assertThat(second.status()).isEqualTo(first.status());
        assertThat(second.body()).isEqualTo(first.body());
        assertThat(second.replayed()).isTrue();
        return first;
    }

    @Test
    void reusingAKeyForADifferentRequestIsRefused() {
        var account = shop().account(10_000);
        var first = shop().hold(account, 1_000);
        var second = shop().hold(account, 1_000);
        var key = Api.newKey();
        shop().post("/v1/authorizations/" + first + "/captures", key, Api.amountBody(100)).expect(200);

        // other body, other resource, other operation
        shop().post("/v1/authorizations/" + first + "/captures", key, Api.amountBody(101))
                .expectError(422, "idempotency_key_reused");
        shop().post("/v1/authorizations/" + second + "/captures", key, Api.amountBody(100))
                .expectError(422, "idempotency_key_reused");
        shop().post("/v1/authorizations/" + first + "/refunds", key, Api.amountBody(100))
                .expectError(422, "idempotency_key_reused");

        shop().expectAccount(account, 9_900, 1_900);
    }

    @Test
    void eachMerchantHasItsOwnKeys() {
        var account = shop().account(10_000);
        var key = Api.newKey();

        var mine = shop().post("/v1/authorizations", key, Api.authorizationBody(account, 100)).expect(201);
        var theirs = merchant("shop-b").post("/v1/authorizations", key, Api.authorizationBody(account, 200))
                .expect(201);

        assertThat(theirs.replayed()).isFalse();
        assertThat(theirs.id()).isNotEqualTo(mine.id());
        shop().expectAccount(account, 10_000, 300);
    }

    @Test
    void anErrorIsNotStoredSoTheKeyStaysUsable() {
        var account = shop().account(10_000);
        var id = shop().hold(account, 1_000);
        var path = "/v1/authorizations/" + id + "/captures";
        var key = Api.newKey();
        shop().post(path, key, "{\"amount\":0}").expectError(400, "invalid_request");
        shop().post(path, key, Api.amountBody(5_000)).expectError(422, "amount_exceeds_held");

        var accepted = shop().post(path, key, Api.amountBody(1_000)).expect(200);

        assertThat(accepted.replayed()).isFalse();
        shop().expectAccount(account, 9_000, 0);
    }

    @Test
    void aStoredDeclineStaysADeclineEvenWhenTheMoneyIsThere() {
        var account = shop().account(100);
        var blocking = shop().hold(account, 100);
        var key = Api.newKey();
        var body = Api.authorizationBody(account, 50);
        var declined = shop().post("/v1/authorizations", key, body).expect(201).expectMoney("DECLINED", 0, 0, 0);
        shop().voidHold(blocking).expect(200);

        var replay = shop().post("/v1/authorizations", key, body).expect(201);

        assertThat(replay.body()).isEqualTo(declined.body());
        assertThat(replay.replayed()).isTrue();
        shop().expectAccount(account, 100, 0);
        shop().authorize(account, 50).expect(201).expectMoney("AUTHORIZED", 0, 0, 0);
    }

    @Test
    void thirtyTwoSimultaneousCopiesExecuteOnce() {
        var account = shop().account(100_000);
        var key = Api.newKey();
        var body = Api.authorizationBody(account, 100);
        var copies = new ArrayList<Callable<Api.Response>>();
        for (int i = 0; i < 32; i++) {
            copies.add(() -> shop().postRetrying("/v1/authorizations", key, body));
        }

        var responses = atOnce(copies);

        assertThat(responses).allSatisfy(response -> response.expect(201));
        assertThat(responses).extracting(Api.Response::body).containsOnly(responses.getFirst().body());
        assertThat(responses).filteredOn(response -> !response.replayed()).hasSize(1);
        shop().expectAccount(account, 100_000, 100);
    }

    @Test
    void keysAreForgottenAfterADayAndNotBefore(@Autowired Idempotency idempotency) {
        var account = shop().account(10_000);
        var old = Api.newKey();
        var recent = Api.newKey();
        var body = Api.authorizationBody(account, 100);
        shop().post("/v1/authorizations", old, body).expect(201);
        shop().post("/v1/authorizations", recent, body).expect(201);
        age(old, "24 hours 1 minute");
        age(recent, "23 hours 59 minutes");
        // More than two batches, so the job has to go on after the first one
        db.sql("""
                INSERT INTO idempotency_keys (client_id, key, request_hash, created_at)
                SELECT 'shop-old', n::text, '', now() - interval '2 days' FROM generate_series(1, 2500) n""").update();

        idempotency.deleteOldKeys();

        assertThat(db.sql("SELECT count(*) FROM idempotency_keys WHERE client_id = 'shop-old'").query(Long.class).single())
                .isZero();
        assertThat(shop().post("/v1/authorizations", old, body).expect(201).replayed()).isFalse();
        assertThat(shop().post("/v1/authorizations", recent, body).expect(201).replayed()).isTrue();
    }

    private void age(String key, String interval) {
        assertThat(db.sql("UPDATE idempotency_keys SET created_at = now() - ?::interval WHERE key = ?")
                .params(interval, key).update()).isOne();
    }
}
