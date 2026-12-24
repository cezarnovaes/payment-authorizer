package com.cezar.authorizer;

import java.time.Instant;
import java.util.UUID;

record Account(UUID id, String currency, long balance, long held, long available, Instant createdAt) {
}
