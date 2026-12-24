package com.cezar.authorizer;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** One merchant talking to the service over real HTTP. */
final class Api {

    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    private final String baseUrl;
    private final String token;

    Api(String baseUrl, String token) {
        this.baseUrl = baseUrl;
        this.token = token;
    }

    record Response(int status, HttpHeaders headers, String body) {

        JsonNode json() {
            return JsonMapper.shared().readTree(body);
        }

        String text(String field) {
            var node = json().path(field);
            return node.isNull() ? null : node.asString();
        }

        long number(String field) {
            var node = json().path(field);
            assertThat(node.isIntegralNumber()).as("%s is an integer in %s", field, body).isTrue();
            return node.asLong();
        }

        String id() {
            return text("id");
        }

        boolean replayed() {
            return headers.firstValue("Idempotency-Replayed").map("true"::equals).orElse(false);
        }

        Response expect(int expected) {
            assertThat(status).as("status, body: %s", body).isEqualTo(expected);
            return this;
        }

        /** An RFC 9457 problem with the contract's extra code. */
        Response expectError(int expected, String code) {
            expect(expected);
            assertThat(headers.firstValue("Content-Type").orElse("")).startsWith("application/problem+json");
            assertThat(text("code")).as(body).isEqualTo(code);
            return this;
        }

        Response expectMoney(String state, long captured, long released, long refunded) {
            assertThat(text("status")).as(body).isEqualTo(state);
            assertThat(number("captured")).as("captured in %s", body).isEqualTo(captured);
            assertThat(number("released")).as("released in %s", body).isEqualTo(released);
            assertThat(number("refunded")).as("refunded in %s", body).isEqualTo(refunded);
            long held = state.equals("DECLINED") ? 0 : number("amount") - captured - released;
            assertThat(number("held")).as("held in %s", body).isEqualTo(held);
            return this;
        }
    }

    static String newKey() {
        return UUID.randomUUID().toString();
    }

    Response get(String path) {
        return send(request(path).GET());
    }

    /** A null key or body leaves the header or the body out. */
    Response post(String path, String key, String body) {
        var request = request(path).POST(body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body));
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        if (key != null) {
            request.header("Idempotency-Key", key);
        }
        return send(request);
    }

    /** What a well-behaved client does with 503 try_again: the same request with the same key. */
    Response postRetrying(String path, String key, String body) {
        var deadline = System.nanoTime() + Duration.ofSeconds(90).toNanos();
        while (true) {
            var response = post(path, key, body);
            if (response.status() != 503 || System.nanoTime() > deadline) {
                return response;
            }
            response.expectError(503, "try_again");
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    Response openAccount(long balance) {
        return post("/v1/accounts", newKey(), accountBody("USD", balance));
    }

    String account(long balance) {
        return openAccount(balance).expect(201).id();
    }

    Response authorize(String accountId, long amount) {
        return post("/v1/authorizations", newKey(), authorizationBody(accountId, amount));
    }

    /** An approved hold. */
    String hold(String accountId, long amount) {
        var response = authorize(accountId, amount).expect(201);
        assertThat(response.text("status")).isEqualTo("AUTHORIZED");
        return response.id();
    }

    Response capture(String id, long amount) {
        return post("/v1/authorizations/" + id + "/captures", newKey(), amountBody(amount));
    }

    Response voidHold(String id) {
        return post("/v1/authorizations/" + id + "/void", newKey(), null);
    }

    Response refund(String id, long amount) {
        return post("/v1/authorizations/" + id + "/refunds", newKey(), amountBody(amount));
    }

    Response authorization(String id) {
        return get("/v1/authorizations/" + id);
    }

    void expectAccount(String id, long balance, long held) {
        var account = get("/v1/accounts/" + id).expect(200);
        assertThat(account.number("balance")).as("balance").isEqualTo(balance);
        assertThat(account.number("held")).as("held").isEqualTo(held);
        assertThat(account.number("available")).as("available").isEqualTo(balance - held);
    }

    static String accountBody(String currency, long openingBalance) {
        return "{\"currency\":\"%s\",\"openingBalance\":%d}".formatted(currency, openingBalance);
    }

    static String authorizationBody(String accountId, long amount) {
        return "{\"accountId\":\"%s\",\"amount\":%d,\"currency\":\"USD\",\"reference\":\"order-1\"}"
                .formatted(accountId, amount);
    }

    static String amountBody(long amount) {
        return "{\"amount\":%d}".formatted(amount);
    }

    private HttpRequest.Builder request(String path) {
        var request = HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(Duration.ofSeconds(60));
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        return request;
    }

    private static Response send(HttpRequest.Builder request) {
        try {
            var response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
            return new Response(response.statusCode(), response.headers(), response.body());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
