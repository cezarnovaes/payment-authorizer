package com.cezar.authorizer;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

class ConcurrencyTest extends IntegrationTest {

    @Test
    void twoHundredParallelAuthorizationsAgainstMoneyForFiftyApproveExactlyFifty() {
        var account = shop().account(5_000);
        var calls = new ArrayList<Callable<Api.Response>>();
        for (int i = 0; i < 200; i++) {
            calls.add(() -> shop().postRetrying("/v1/authorizations", Api.newKey(),
                    Api.authorizationBody(account, 100)));
        }

        var responses = atOnce(calls);

        assertThat(responses).allSatisfy(response -> response.expect(201));
        assertThat(responses).filteredOn(r -> r.text("status").equals("AUTHORIZED")).hasSize(50);
        assertThat(responses).filteredOn(r -> r.text("status").equals("DECLINED")).hasSize(150);
        shop().expectAccount(account, 5_000, 5_000);
    }

    @Test
    void parallelCapturesNeverTakeMoreThanTheHold() {
        var account = shop().account(10_000);
        var id = shop().hold(account, 1_000);
        var calls = new ArrayList<Callable<Api.Response>>();
        for (int i = 0; i < 40; i++) {
            calls.add(() -> capture(id, 70));
        }

        var responses = atOnce(calls);

        assertThat(responses).filteredOn(r -> r.status() == 200).hasSize(14);
        assertThat(responses).filteredOn(r -> r.status() != 200)
                .allSatisfy(r -> r.expectError(422, "amount_exceeds_held"));
        shop().authorization(id).expect(200).expectMoney("AUTHORIZED", 980, 0, 0);
        shop().expectAccount(account, 9_020, 20);
    }

    @Test
    void parallelRefundsNeverReturnMoreThanWasCaptured() {
        var account = shop().account(10_000);
        var id = shop().hold(account, 1_000);
        shop().capture(id, 1_000).expect(200);
        var calls = new ArrayList<Callable<Api.Response>>();
        for (int i = 0; i < 30; i++) {
            calls.add(() -> shop().postRetrying("/v1/authorizations/" + id + "/refunds", Api.newKey(),
                    Api.amountBody(100)));
        }

        var responses = atOnce(calls);

        assertThat(responses).filteredOn(r -> r.status() == 200).hasSize(10);
        assertThat(responses).filteredOn(r -> r.status() != 200)
                .allSatisfy(r -> r.expectError(422, "amount_exceeds_captured"));
        shop().expectAccount(account, 10_000, 0);
    }

    @Test
    void aCaptureRacingAVoidLeavesOneConsistentResult() {
        var account = shop().account(100_000);
        for (int round = 0; round < 30; round++) {
            var id = shop().hold(account, 1_000);

            var responses = atOnce(List.<Callable<Api.Response>>of(
                    () -> capture(id, 400),
                    () -> shop().postRetrying("/v1/authorizations/" + id + "/void", Api.newKey(), null)));

            var capture = responses.get(0);
            responses.get(1).expect(200);
            var result = shop().authorization(id).expect(200);
            if (capture.status() == 200) {
                result.expectMoney("CAPTURED", 400, 600, 0);
            } else {
                capture.expectError(409, "authorization_closed");
                result.expectMoney("VOIDED", 0, 1_000, 0);
            }
        }
    }

    @Test
    void randomOperationsFromManyThreadsNeverDeadlockOrFail() {
        long deadlocksBefore = deadlocks();
        var accounts = List.of(shop().account(3_000), shop().account(3_000), shop().account(3_000));
        var open = new CopyOnWriteArrayList<String>();
        var workers = new ArrayList<Callable<List<Api.Response>>>();
        for (int worker = 0; worker < 24; worker++) {
            var random = new Random(worker);
            workers.add(() -> {
                var responses = new ArrayList<Api.Response>();
                for (int step = 0; step < 40; step++) {
                    responses.add(randomOperation(random, accounts, open));
                }
                return responses;
            });
        }

        var responses = atOnce(workers).stream().flatMap(List::stream).toList();

        assertThat(responses).extracting(Api.Response::status).containsOnly(200, 201, 409, 422)
                .contains(200, 201);
        assertThat(deadlocks()).as("deadlocks PostgreSQL had to break").isEqualTo(deadlocksBefore);
    }

    private Api.Response randomOperation(Random random, List<String> accounts, List<String> ids) {
        int operation = ids.isEmpty() ? 0 : random.nextInt(4);
        long amount = 1 + random.nextInt(300);
        if (operation == 0) {
            var response = shop().postRetrying("/v1/authorizations", Api.newKey(),
                    Api.authorizationBody(accounts.get(random.nextInt(accounts.size())), amount));
            if (response.status() == 201) {
                ids.add(response.id());
            }
            return response;
        }
        // Recent ones are more likely to still be open
        var id = ids.get(ids.size() - 1 - random.nextInt(Math.min(ids.size(), 12)));
        var path = "/v1/authorizations/" + id;
        return switch (operation) {
            case 1 -> capture(id, amount);
            case 2 -> shop().postRetrying(path + "/void", Api.newKey(), null);
            default -> shop().postRetrying(path + "/refunds", Api.newKey(), Api.amountBody(amount));
        };
    }

    private Api.Response capture(String id, long amount) {
        return shop().postRetrying("/v1/authorizations/" + id + "/captures", Api.newKey(), Api.amountBody(amount));
    }

    private long deadlocks() {
        return db.sql("SELECT deadlocks FROM pg_stat_database WHERE datname = current_database()")
                .query(Long.class).single();
    }
}
