package com.cezar.authorizer;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The real application on a real PostgreSQL. After every test the ledger must still add up. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
abstract class IntegrationTest {

    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18-alpine");

    static {
        POSTGRES.start();
    }

    @DynamicPropertySource
    static void environment(DynamicPropertyRegistry registry) {
        registry.add("DB_URL", POSTGRES::getJdbcUrl);
        registry.add("DB_USER", POSTGRES::getUsername);
        registry.add("DB_PASSWORD", POSTGRES::getPassword);
        registry.add("OAUTH_ISSUER", () -> Tokens.ISSUER);
        registry.add("OAUTH_JWKS_URI", () -> Tokens.JWKS_URI);
        registry.add("management.server.port", () -> 0);
        // The expiry job of this instance stays quiet; ExpiryTest starts the replicas that run it
        registry.add("authorizer.expiry-interval", () -> "1h");
    }

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcClient db;

    Api merchant(String clientId) {
        return withToken(Tokens.of(clientId));
    }

    Api withToken(String token) {
        return new Api("http://localhost:" + port, token);
    }

    Api shop() {
        return merchant("shop-a");
    }

    /** Releases all the calls at the same instant and returns their results in order. */
    static <T> List<T> atOnce(List<Callable<T>> calls) {
        var start = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = calls.stream().map(call -> executor.submit(() -> {
                start.await();
                return call.call();
            })).toList();
            start.countDown();
            var results = new ArrayList<T>();
            for (var future : futures) {
                results.add(future.get());
            }
            return results;
        } catch (InterruptedException | ExecutionException e) {
            throw new IllegalStateException(e);
        }
    }

    long ledgerEntries(String authorizationId, String type) {
        return db.sql("SELECT count(*) FROM ledger_entries WHERE authorization_id = ? AND type = ?")
                .params(UUID.fromString(authorizationId), type)
                .query(Long.class).single();
    }

    /** Puts the deadline in the past: the database clock is the only clock. */
    void pastDeadline(String authorizationId) {
        assertThat(db.sql("UPDATE authorizations SET expires_at = now() - interval '1 second' WHERE id = ?")
                .param(UUID.fromString(authorizationId))
                .update()).isOne();
    }

    @AfterEach
    void theLedgerAddsUp() {
        assertNoRows("accounts that differ from their ledger", """
                SELECT a.id FROM accounts a LEFT JOIN ledger_entries l ON l.account_id = a.id
                GROUP BY a.id
                HAVING a.balance <> coalesce(sum(l.balance_delta), 0) OR a.held <> coalesce(sum(l.held_delta), 0)
                """);
        assertNoRows("accounts whose held differs from the open authorizations", """
                SELECT a.id FROM accounts a
                LEFT JOIN authorizations z ON z.account_id = a.id AND z.status = 'AUTHORIZED'
                GROUP BY a.id
                HAVING a.held <> coalesce(sum(z.amount - z.captured - z.released), 0)
                """);
        assertNoRows("authorizations that differ from their ledger", """
                SELECT z.id FROM authorizations z LEFT JOIN ledger_entries l ON l.authorization_id = z.id
                GROUP BY z.id
                HAVING z.captured <> -coalesce(sum(l.balance_delta) FILTER (WHERE l.type = 'CAPTURE'), 0)
                    OR z.captured <> -coalesce(sum(l.held_delta) FILTER (WHERE l.type = 'CAPTURE'), 0)
                    OR z.released <> -coalesce(sum(l.held_delta) FILTER (WHERE l.type IN ('VOID', 'EXPIRY')), 0)
                    OR z.refunded <> coalesce(sum(l.balance_delta) FILTER (WHERE l.type = 'REFUND'), 0)
                    OR coalesce(sum(l.held_delta) FILTER (WHERE l.type = 'HOLD'), 0)
                        <> CASE WHEN z.status = 'DECLINED' THEN 0 ELSE z.amount END
                    OR (z.status = 'DECLINED' AND count(l.id) > 0)
                """);
    }

    private void assertNoRows(String what, String sql) {
        assertThat(db.sql(sql).query(UUID.class).list()).as(what).isEmpty();
    }
}
