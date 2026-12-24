package com.cezar.authorizer;

import java.sql.SQLException;
import java.util.Set;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.transaction.TransactionException;

/** An answer other than success. Thrown inside a transaction, it also rolls it back. */
class ApiException extends RuntimeException {

    // lock_timeout, and a write sent to a server that a failover has just turned into a read-only replica.
    // Spring has no exception of its own for these two
    private static final Set<String> TEMPORARY_SQL_STATES = Set.of("55P03", "25006");

    private final HttpStatus status;
    private final String code;

    ApiException(HttpStatus status, String code, String detail) {
        super(detail);
        this.status = status;
        this.code = code;
    }

    static ApiException invalid(String detail) {
        return new ApiException(HttpStatus.BAD_REQUEST, "invalid_request", detail);
    }

    static ApiException tryAgain() {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "try_again", "The service is busy; send the same request again shortly");
    }

    /** What the caller should be told about any failure. */
    static ApiException from(Exception e) {
        if (e instanceof ApiException already) {
            return already;
        }
        return isTemporary(e) ? tryAgain()
                : new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "internal_error", "Something went wrong on our side");
    }

    /**
     * A failed commit counts as temporary although it may have reached the database: with the same Idempotency-Key the
     * retry finds out, and gets the saved answer if it did.
     */
    private static boolean isTemporary(Exception e) {
        if (e instanceof TransactionException // no connection to begin with, or lost at commit or rollback
                || e instanceof TransientDataAccessException // deadlock, timeout
                || e instanceof DataAccessResourceFailureException // connection lost, server shutting down
                || e instanceof AuthenticationServiceException) { // the issuer's keys could not be fetched
            return true;
        }
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && sql.getSQLState() != null && TEMPORARY_SQL_STATES.contains(sql.getSQLState())) {
                return true;
            }
        }
        return false;
    }

    HttpStatus status() {
        return status;
    }

    String code() {
        return code;
    }
}
