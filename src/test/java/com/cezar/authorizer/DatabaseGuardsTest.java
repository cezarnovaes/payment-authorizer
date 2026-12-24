package com.cezar.authorizer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class DatabaseGuardsTest extends IntegrationTest {

    @Test
    void theLedgerIsAppendOnly() {
        var account = UUID.fromString(shop().account(1_000));

        assertThatThrownBy(() -> db.sql("UPDATE ledger_entries SET balance_delta = 0 WHERE account_id = ?")
                .param(account).update()).hasMessageContaining("append-only");
        assertThatThrownBy(() -> db.sql("DELETE FROM ledger_entries WHERE account_id = ?")
                .param(account).update()).hasMessageContaining("append-only");
    }

    @Test
    void aRequestStuckBehindALockedAccountIsAskedToTryAgain() throws SQLException {
        var account = shop().account(1_000);
        var id = shop().hold(account, 500);
        var key = Api.newKey();
        var path = "/v1/authorizations/" + id + "/captures";

        try (var other = lock("accounts", account)) {
            var blocked = shop().post(path, key, Api.amountBody(100)).expectError(503, "try_again");
            assertThat(blocked.headers().firstValue("Retry-After")).contains("1");
            shop().authorize(account, 100).expectError(503, "try_again");
            other.rollback();
        }

        // The 503 was not stored: the same key now does the work
        assertThat(shop().post(path, key, Api.amountBody(100)).expect(200).replayed()).isFalse();
        shop().expectAccount(account, 900, 400);
    }

    @Test
    void theLocksOfAReplicaThatVanishedHalfwayAreReleased(@Autowired HikariDataSource pool) throws SQLException {
        var account = shop().account(1_000);
        // One of the application's own connections takes the lock and is never heard of again
        try (var vanished = pool.getConnection()) {
            vanished.setAutoCommit(false);
            try (var statement = vanished.prepareStatement("UPDATE accounts SET held = 1000 WHERE id = ?")) {
                statement.setObject(1, UUID.fromString(account));
                statement.executeUpdate();
            }

            shop().postRetrying("/v1/authorizations", Api.newKey(), Api.authorizationBody(account, 700))
                    .expect(201).expectMoney("AUTHORIZED", 0, 0, 0);
            pool.evictConnection(vanished);
        }
        shop().expectAccount(account, 1_000, 700);
    }

    private Connection lock(String table, String id) throws SQLException {
        var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword());
        connection.setAutoCommit(false);
        try (var statement = connection.prepareStatement("SELECT 1 FROM " + table + " WHERE id = ? FOR UPDATE")) {
            statement.setObject(1, UUID.fromString(id));
            statement.executeQuery();
        }
        return connection;
    }
}
