package com.cezar.authorizer;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** Balances, holds and the ledger. No other class writes to these tables. */
@Repository
class Accounts {

    enum EntryType { OPENING, HOLD, CAPTURE, VOID, EXPIRY, REFUND }

    private static final String COLUMNS = "id, currency, balance, held, balance - held AS available, created_at";

    private final JdbcClient jdbc;

    Accounts(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    Account open(String currency, long openingBalance) {
        Account account = jdbc.sql("INSERT INTO accounts (id, currency, balance) VALUES (uuidv7(), :currency, :balance) RETURNING " + COLUMNS)
                .param("currency", currency)
                .param("balance", openingBalance)
                .query(Accounts::map).single();
        record(EntryType.OPENING, account.id(), null, openingBalance, 0);
        return account;
    }

    Account find(UUID id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM accounts WHERE id = :id")
                .param("id", id)
                .query(Accounts::map).optional()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "not_found", "There is no such account"));
    }

    /**
     * Checks and holds in one statement. PostgreSQL locks the row and evaluates the condition again on its latest
     * version, so two requests can never both spend the same money.
     *
     * @return false when the account does not have the money
     */
    boolean hold(UUID id, long amount) {
        return jdbc.sql("UPDATE accounts SET held = held + :amount WHERE id = :id AND balance - held >= :amount")
                .param("id", id)
                .param("amount", amount)
                .update() == 1;
    }

    /** For changes that need no check of the balance: the authorization they belong to already covers them. */
    void apply(EntryType type, Authorization authorization, long balanceDelta, long heldDelta) {
        jdbc.sql("UPDATE accounts SET balance = balance + :balance, held = held + :held WHERE id = :id")
                .param("id", authorization.accountId())
                .param("balance", balanceDelta)
                .param("held", heldDelta)
                .update();
        record(type, authorization.accountId(), authorization.id(), balanceDelta, heldDelta);
    }

    void record(EntryType type, UUID account, UUID authorization, long balanceDelta, long heldDelta) {
        jdbc.sql("""
                        INSERT INTO ledger_entries (account_id, authorization_id, type, balance_delta, held_delta)
                        VALUES (:account, :authorization, :type, :balance, :held)""")
                .param("account", account)
                .param("authorization", authorization)
                .param("type", type.name())
                .param("balance", balanceDelta)
                .param("held", heldDelta)
                .update();
    }

    private static Account map(ResultSet row, int number) throws SQLException {
        return new Account(
                row.getObject("id", UUID.class),
                row.getString("currency"),
                row.getLong("balance"),
                row.getLong("held"),
                row.getLong("available"),
                row.getObject("created_at", OffsetDateTime.class).toInstant());
    }
}
