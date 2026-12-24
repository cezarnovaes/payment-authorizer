package com.cezar.authorizer;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("authorizer")
record AuthorizerProperties(Duration holdDuration, Duration expiryInterval, Duration idempotencyRetention) {
}
