package com.cezar.authorizer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.micrometer.core.instrument.MeterRegistry;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

class ExpiryTest extends IntegrationTest {

    @Test
    void afterTheDeadlineCaptureAndVoidAreRefusedEvenBeforeTheJobRuns() {
        var account = shop().account(10_000);
        var id = shop().hold(account, 1_000);
        shop().capture(id, 300).expect(200);
        pastDeadline(id);

        shop().capture(id, 100).expectError(409, "authorization_expired");
        shop().voidHold(id).expectError(409, "authorization_expired");

        shop().authorization(id).expect(200).expectMoney("AUTHORIZED", 300, 0, 0);
        shop().expectAccount(account, 9_700, 700);
    }

    @Test
    void aCaptureThatWaitedForTheLockPastTheDeadlineIsRefused() throws Exception {
        var account = shop().account(10_000);
        var id = shop().hold(account, 1_000);

        try (var other = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                        POSTGRES.getPassword());
                var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            other.setAutoCommit(false);
            var lock = other.prepareStatement("SELECT 1 FROM authorizations WHERE id = ? FOR UPDATE");
            lock.setObject(1, UUID.fromString(id));
            lock.execute();
            var capture = executor.submit(() -> shop().capture(id, 100));
            await().atMost(Duration.ofSeconds(2)).until(() -> db
                    .sql("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'")
                    .query(Long.class).single() > 0);
            // The deadline passes while the request, which started before it, is still waiting
            var expire = other.prepareStatement("UPDATE authorizations SET expires_at = clock_timestamp() WHERE id = ?");
            expire.setObject(1, UUID.fromString(id));
            expire.execute();
            other.commit();

            capture.get().expectError(409, "authorization_expired");
        }
        shop().expectAccount(account, 10_000, 1_000);
    }

    @Test
    @SuppressWarnings("try") // the replicas only need to be running
    void twoReplicasReleaseEveryDueHoldExactlyOnce() {
        var account = shop().account(100_000);
        var untouched = new ArrayList<String>();
        for (int i = 0; i < 300; i++) {
            untouched.add(shop().hold(account, 100));
        }
        var partlyCaptured = shop().hold(account, 1_000);
        shop().capture(partlyCaptured, 250).expect(200);
        var notDue = shop().hold(account, 500);

        try (var first = replica(); var second = replica()) {
            // In one statement and with both already running, so that they compete for the same holds
            assertThat(db.sql("UPDATE authorizations SET expires_at = now() - interval '1 second' WHERE account_id = ? AND id <> ?")
                    .params(UUID.fromString(account), UUID.fromString(notDue)).update()).isEqualTo(301);
            awaitClosed(partlyCaptured);
            untouched.forEach(this::awaitClosed);
            sleep(Duration.ofMillis(500));

            assertThat(expiredBy(first)).as("holds expired by the first replica").isPositive();
            assertThat(expiredBy(second)).as("holds expired by the second replica").isPositive();
            assertNoJobFailed(first);
            assertNoJobFailed(second);
        }

        for (var id : untouched) {
            shop().authorization(id).expect(200).expectMoney("EXPIRED", 0, 100, 0);
            assertThat(ledgerEntries(id, "EXPIRY")).isOne();
        }
        shop().authorization(partlyCaptured).expect(200).expectMoney("CAPTURED", 250, 750, 0);
        assertThat(ledgerEntries(partlyCaptured, "EXPIRY")).isOne();
        shop().authorization(notDue).expect(200).expectMoney("AUTHORIZED", 0, 0, 0);
        shop().expectAccount(account, 99_750, 500);
        assertThat(shop().capture(untouched.getFirst(), 1).status()).isEqualTo(409);
        shop().refund(partlyCaptured, 250).expect(200);
    }

    @Test
    @SuppressWarnings("try") // the replicas only need to be running
    void capturesRacingTheExpiryJobLeaveOneConsistentResult() {
        var account = shop().account(100_000);
        var ids = new ArrayList<String>();
        for (int i = 0; i < 20; i++) {
            ids.add(shop().hold(account, 1_000));
        }

        try (var first = replica(); var second = replica()) {
            // Deadlines a moment ahead, spread out, so captures land before, during and after expiry
            for (int i = 0; i < ids.size(); i++) {
                db.sql("UPDATE authorizations SET expires_at = now() + ? * interval '1 millisecond' WHERE id = ?")
                        .params(200 + i * 40, UUID.fromString(ids.get(i))).update();
            }
            var calls = new ArrayList<Callable<Void>>();
            for (var id : ids) {
                calls.add(() -> {
                    Api.Response response;
                    do {
                        response = shop().capture(id, 1);
                        if (response.status() != 200) {
                            assertThat(response.status()).as(response.body()).isIn(409, 503);
                        }
                        sleep(Duration.ofMillis(10));
                    } while (response.status() == 503 || response.status() == 200 && response.number("held") > 0);
                    return null;
                });
            }
            atOnce(calls);
            ids.forEach(this::awaitClosed);
        }

        for (var id : ids) {
            var result = shop().authorization(id).expect(200);
            long captured = result.number("captured");
            result.expectMoney(captured == 0 ? "EXPIRED" : "CAPTURED", captured, 1_000 - captured, 0);
            assertThat(ledgerEntries(id, "EXPIRY")).isOne();
            assertThat(db.sql("""
                    SELECT count(*) FROM ledger_entries l JOIN authorizations z ON z.id = l.authorization_id
                    WHERE z.id = ? AND l.type = 'CAPTURE' AND l.created_at >= z.expires_at
                    """).param(UUID.fromString(id)).query(Long.class).single())
                    .as("captures after the deadline").isZero();
        }
    }

    /** One more instance of the application on the same database, running the expiry job all the time. */
    private ConfigurableApplicationContext replica() {
        return new SpringApplicationBuilder(AuthorizerApplication.class).run(
                "--server.port=0",
                "--management.server.port=0",
                "--authorizer.expiry-interval=50ms",
                "--spring.jmx.enabled=false",
                "--DB_URL=" + POSTGRES.getJdbcUrl(),
                "--DB_USER=" + POSTGRES.getUsername(),
                "--DB_PASSWORD=" + POSTGRES.getPassword(),
                "--DB_POOL_SIZE=5",
                "--OAUTH_ISSUER=" + Tokens.ISSUER,
                "--OAUTH_JWKS_URI=" + Tokens.JWKS_URI);
    }

    private static double expiredBy(ConfigurableApplicationContext replica) {
        return replica.getBean(MeterRegistry.class).get("authorizer.operations").tag("operation", "expire").counter().count();
    }

    /** Without row locks the constraints would still stop a double release, and only a failed job would show it. */
    private static void assertNoJobFailed(ConfigurableApplicationContext replica) {
        assertThat(replica.getBean(MeterRegistry.class).get("tasks.scheduled.execution").timers())
                .isNotEmpty()
                .allSatisfy(timer -> assertThat(timer.getId().getTag("outcome")).isEqualTo("SUCCESS"));
    }

    private void awaitClosed(String id) {
        await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(20)).until(() -> !db
                .sql("SELECT status FROM authorizations WHERE id = ?").param(UUID.fromString(id))
                .query(String.class).single().equals("AUTHORIZED"));
    }

    private static void sleep(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
