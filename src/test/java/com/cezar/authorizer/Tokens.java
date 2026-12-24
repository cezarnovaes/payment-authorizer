package com.cezar.authorizer;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.function.Consumer;

/** A tiny OAuth2 issuer: one RSA key, served as a JWKS, so the application validates tokens for real. */
final class Tokens {

    static final String ISSUER = "http://issuer.test";
    static final String ALL_SCOPES = "authorizer/accounts authorizer/payments";

    private static final RSAKey KEY = newKey();
    static final String JWKS_URI = serveJwks();

    private Tokens() {
    }

    static String of(String clientId) {
        return custom(claims -> claims.claim("client_id", clientId));
    }

    static String withScope(String clientId, String scope) {
        return custom(claims -> claims.claim("client_id", clientId).claim("scope", scope));
    }

    /** A valid token without client_id; the caller changes what it wants to break. */
    static String custom(Consumer<JWTClaimsSet.Builder> change) {
        return sign(KEY, change);
    }

    /** Same key id as the published key, another private key: only the signature check can catch it. */
    static String forged(String clientId) {
        return sign(newKey(), claims -> claims.claim("client_id", clientId));
    }

    private static String sign(RSAKey key, Consumer<JWTClaimsSet.Builder> change) {
        var claims = new JWTClaimsSet.Builder()
                .issuer(ISSUER)
                .subject("test")
                .claim("scope", ALL_SCOPES)
                .issueTime(Date.from(Instant.now().minusSeconds(5)))
                .expirationTime(Date.from(Instant.now().plusSeconds(3600)));
        change.accept(claims);
        var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(), claims.build());
        try {
            jwt.sign(new RSASSASigner(key));
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
        return jwt.serialize();
    }

    private static RSAKey newKey() {
        try {
            return new RSAKeyGenerator(2048).keyID("test-key").generate();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String serveJwks() {
        try {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            var jwks = new JWKSet(KEY.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
            server.createContext("/jwks", exchange -> {
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, jwks.length);
                try (var out = exchange.getResponseBody()) {
                    out.write(jwks);
                }
            });
            server.start();
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/jwks";
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
