package com.cezar.authorizer;

import com.cezar.authorizer.Accounts.EntryType;
import com.cezar.authorizer.Authorization.Status;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * The life of an authorization. Every change locks the authorization first and the account second: with one order for
 * everybody, a capture, a void and the expiry job can wait for each other but never deadlock.
 */
@Repository
class Authorizations {

    private static final String COLUMNS = """
            id, account_id, reference, currency, amount, captured, released, refunded,
            CASE status WHEN 'DECLINED' THEN 0 ELSE amount - captured - released END AS held,
            status, decline_reason, expires_at, created_at""";

    private final JdbcClient jdbc;
    private final Accounts accounts;
    private final AuthorizerProperties properties;

    Authorizations(JdbcClient jdbc, Accounts accounts, AuthorizerProperties properties) {
        this.jdbc = jdbc;
        this.accounts = accounts;
        this.properties = properties;
    }

    @Transactional
    Authorization authorize(String merchant, UUID accountId, long amount, String currency, String reference) {
        if (!accounts.find(accountId).currency().equals(currency)) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "currency_mismatch", "The account is in another currency");
        }
        boolean held = accounts.hold(accountId, amount);
        Authorization authorization = jdbc.sql("""
                        INSERT INTO authorizations
                            (id, account_id, merchant_id, reference, currency, amount, status, decline_reason, expires_at)
                        VALUES (uuidv7(), :account, :merchant, :reference, :currency, :amount, :status, :declineReason,
                                now() + make_interval(secs => :holdSeconds))
                        RETURNING\s""" + COLUMNS)
                .param("account", accountId)
                .param("merchant", merchant)
                .param("reference", reference)
                .param("currency", currency)
                .param("amount", amount)
                .param("status", (held ? Status.AUTHORIZED : Status.DECLINED).name())
                .param("declineReason", held ? null : "INSUFFICIENT_FUNDS")
                .param("holdSeconds", (double) properties.holdDuration().toSeconds())
                .query(Authorizations::map).single();
        if (held) {
            accounts.record(EntryType.HOLD, accountId, authorization.id(), 0, amount);
        }
        return authorization;
    }

    Authorization find(String merchant, UUID id) {
        return select(merchant, id, "");
    }

    @Transactional
    Authorization capture(String merchant, UUID id, long amount) {
        Authorization current = lockOpen(merchant, id);
        if (amount > current.held()) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "amount_exceeds_held", "Only " + current.held() + " is still held");
        }
        Status status = amount == current.held() ? Status.CAPTURED : Status.AUTHORIZED;
        accounts.apply(EntryType.CAPTURE, current, -amount, -amount);
        return update(id, status, amount, 0, 0);
    }

    @Transactional
    Authorization voidHold(String merchant, UUID id) {
        return release(lockOpen(merchant, id), Status.VOIDED, EntryType.VOID);
    }

    @Transactional
    Authorization refund(String merchant, UUID id, long amount) {
        Authorization current = select(merchant, id, "FOR UPDATE");
        long refundable = current.captured() - current.refunded();
        if (amount > refundable) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "amount_exceeds_captured", "Only " + refundable + " can still be refunded");
        }
        accounts.apply(EntryType.REFUND, current, amount, 0);
        return update(id, current.status(), 0, 0, amount);
    }

    /**
     * Expires the hold that is overdue the longest, in a transaction of its own. SKIP LOCKED makes every replica pick
     * a different one, and leaves alone the ones a request is working on.
     *
     * @return false when nothing is due
     */
    @Transactional
    boolean expireNext() {
        var due = jdbc.sql("SELECT " + COLUMNS + """
                         FROM authorizations
                        WHERE status = 'AUTHORIZED' AND expires_at <= now()
                        ORDER BY expires_at LIMIT 1
                        FOR UPDATE SKIP LOCKED""")
                .query(Authorizations::map).optional();
        due.ifPresent(authorization -> release(authorization, Status.EXPIRED, EntryType.EXPIRY));
        return due.isPresent();
    }

    /** How long the oldest hold has been past its deadline. It stays near zero while the expiry job does its work. */
    double overdueSeconds() {
        return jdbc.sql("""
                        SELECT coalesce(extract(epoch FROM now() - min(expires_at)), 0)::float8
                        FROM authorizations WHERE status = 'AUTHORIZED' AND expires_at <= now()""")
                .query(Double.class).single();
    }

    private Authorization release(Authorization current, Status ifNothingCaptured, EntryType type) {
        Status status = current.captured() > 0 ? Status.CAPTURED : ifNothingCaptured;
        accounts.apply(type, current, 0, -current.held());
        return update(current.id(), status, 0, current.held(), 0);
    }

    private Authorization lockOpen(String merchant, UUID id) {
        Authorization current = select(merchant, id, "FOR UPDATE");
        if (current.status() != Status.AUTHORIZED) {
            throw new ApiException(HttpStatus.CONFLICT, "authorization_closed", "The authorization is " + current.status());
        }
        // A separate statement, and clock_timestamp() instead of now(), which stands still during a transaction:
        // the deadline may have passed while this request was waiting for the lock
        boolean expired = jdbc.sql("SELECT expires_at <= clock_timestamp() FROM authorizations WHERE id = :id")
                .param("id", id)
                .query(Boolean.class).single();
        if (expired) {
            throw new ApiException(HttpStatus.CONFLICT, "authorization_expired", "The authorization expired at " + current.expiresAt());
        }
        return current;
    }

    /** Another merchant's authorization is reported as missing, so nobody can probe for ids. */
    private Authorization select(String merchant, UUID id, String lock) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM authorizations WHERE id = :id AND merchant_id = :merchant " + lock)
                .param("id", id)
                .param("merchant", merchant)
                .query(Authorizations::map).optional()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "not_found", "There is no such authorization"));
    }

    private Authorization update(UUID id, Status status, long captured, long released, long refunded) {
        return jdbc.sql("""
                        UPDATE authorizations
                        SET status = :status, captured = captured + :captured, released = released + :released,
                            refunded = refunded + :refunded
                        WHERE id = :id
                        RETURNING\s""" + COLUMNS)
                .param("id", id)
                .param("status", status.name())
                .param("captured", captured)
                .param("released", released)
                .param("refunded", refunded)
                .query(Authorizations::map).single();
    }

    private static Authorization map(ResultSet row, int number) throws SQLException {
        return new Authorization(
                row.getObject("id", UUID.class),
                row.getObject("account_id", UUID.class),
                row.getString("reference"),
                row.getString("currency"),
                row.getLong("amount"),
                row.getLong("captured"),
                row.getLong("released"),
                row.getLong("refunded"),
                row.getLong("held"),
                Status.valueOf(row.getString("status")),
                row.getString("decline_reason"),
                row.getObject("expires_at", OffsetDateTime.class).toInstant(),
                row.getObject("created_at", OffsetDateTime.class).toInstant());
    }
}
