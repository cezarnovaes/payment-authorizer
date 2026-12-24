package com.cezar.authorizer;

import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Validator;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.function.BiFunction;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Runs an operation at most once per Idempotency-Key. The key, the money and the answer are saved in one transaction:
 * either all of them exist or none does, so there is no moment at which a crash could charge twice or lose an answer.
 */
@Component
class Idempotency {

    private static final int MAX_BODY_BYTES = 8 * 1024;
    private static final int DELETE_BATCH = 1_000;

    private record Answer(int status, String body, String outcome) {
    }

    private record Stored(String requestHash, int status, String body) {
    }

    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;
    private final JsonMapper json;
    private final Validator validator;
    private final MeterRegistry metrics;
    private final AuthorizerProperties properties;

    Idempotency(JdbcClient jdbc, TransactionTemplate transaction, JsonMapper json, Validator validator,
                MeterRegistry metrics, AuthorizerProperties properties) {
        this.jdbc = jdbc;
        this.transaction = transaction;
        this.json = json;
        this.validator = validator;
        this.metrics = metrics;
        this.properties = properties;
    }

    /** @param bodyType Void for an operation that takes no body */
    <T> ResponseEntity<String> run(String operation, HttpServletRequest request, Class<T> bodyType, HttpStatus success,
                                   BiFunction<String, T, ?> work) {
        String outcome = null;
        try {
            String merchant = request.getUserPrincipal().getName();
            String key = key(request);
            byte[] bytes = body(request);
            T body = parse(bytes, bodyType);
            String hash = hash(request, bytes);

            Answer answer = transaction.execute(status -> {
                if (!claim(merchant, key, hash)) {
                    return replay(merchant, key, hash);
                }
                Object result = work.apply(merchant, body);
                // Serialized once: the first answer and every replay are the same bytes
                String text = json.writeValueAsString(result);
                store(merchant, key, success.value(), text);
                boolean declined = result instanceof Authorization a && a.status() == Authorization.Status.DECLINED;
                return new Answer(success.value(), text, declined ? "declined" : "ok");
            });

            outcome = answer.outcome();
            var response = ResponseEntity.status(answer.status()).contentType(MediaType.APPLICATION_JSON);
            if (outcome.equals("replayed")) {
                response.header("Idempotency-Replayed", "true");
            }
            return response.body(answer.body());
        } catch (RuntimeException e) {
            outcome = ApiException.from(e).code();
            throw e;
        } finally {
            metrics.counter("authorizer.operations", "operation", operation, "outcome", outcome == null ? "internal_error" : outcome).increment();
        }
    }

    /** Waits for another transaction that is using the same key, then tells whether the operation is ours to run. */
    private boolean claim(String merchant, String key, String hash) {
        return jdbc.sql("""
                        INSERT INTO idempotency_keys (client_id, key, request_hash) VALUES (:merchant, :key, :hash)
                        ON CONFLICT DO NOTHING""")
                .param("merchant", merchant)
                .param("key", key)
                .param("hash", hash)
                .update() == 1;
    }

    private Answer replay(String merchant, String key, String hash) {
        Stored stored = jdbc.sql("SELECT request_hash, status, body FROM idempotency_keys WHERE client_id = :merchant AND key = :key")
                .param("merchant", merchant)
                .param("key", key)
                .query(Stored.class).optional()
                // Deleted for its age between the two statements
                .orElseThrow(ApiException::tryAgain);
        if (!stored.requestHash().equals(hash)) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "idempotency_key_reused", "This Idempotency-Key was used for a different request");
        }
        return new Answer(stored.status(), stored.body(), "replayed");
    }

    private void store(String merchant, String key, int status, String body) {
        jdbc.sql("UPDATE idempotency_keys SET status = :status, body = :body WHERE client_id = :merchant AND key = :key")
                .param("merchant", merchant)
                .param("key", key)
                .param("status", status)
                .param("body", body)
                .update();
    }

    /** One short transaction per batch, so that a large backlog cannot outlast the statement timeout. */
    void deleteOldKeys() {
        int deleted;
        do {
            deleted = jdbc.sql("""
                            DELETE FROM idempotency_keys WHERE (client_id, key) IN (
                                SELECT client_id, key FROM idempotency_keys
                                WHERE created_at < now() - make_interval(secs => :seconds)
                                ORDER BY created_at LIMIT :batch FOR UPDATE SKIP LOCKED)""")
                    .param("seconds", (double) properties.idempotencyRetention().toSeconds())
                    .param("batch", DELETE_BATCH)
                    .update();
        } while (deleted == DELETE_BATCH);
    }

    private static String key(HttpServletRequest request) {
        String key = request.getHeader("Idempotency-Key");
        if (key == null || !key.matches("[\\x21-\\x7E]{1,100}")) {
            throw ApiException.invalid("Idempotency-Key is required: 1 to 100 visible ASCII characters");
        }
        return key;
    }

    private static byte[] body(HttpServletRequest request) {
        try {
            byte[] bytes = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
            if (bytes.length > MAX_BODY_BYTES) {
                throw ApiException.invalid("The body is limited to " + MAX_BODY_BYTES + " bytes");
            }
            return bytes;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private <T> T parse(byte[] bytes, Class<T> type) {
        if (type == Void.class) {
            if (bytes.length > 0) {
                // Whoever sends an amount to void expects a partial void, which does not exist
                throw ApiException.invalid("This operation takes no body");
            }
            return null;
        }
        T body;
        try {
            body = json.readValue(bytes, type);
        } catch (JacksonException e) {
            throw ApiException.invalid("The body is not the JSON this operation expects");
        }
        if (body == null) {
            throw ApiException.invalid("The body is required");
        }
        String problems = validator.validate(body).stream()
                .map(violation -> violation.getPropertyPath() + " " + violation.getMessage())
                .sorted()
                .collect(Collectors.joining("; "));
        if (!problems.isEmpty()) {
            throw ApiException.invalid(problems);
        }
        return body;
    }

    private static String hash(HttpServletRequest request, byte[] body) {
        try {
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            sha256.update((request.getMethod() + " " + request.getRequestURI() + "\n").getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(sha256.digest(body));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
