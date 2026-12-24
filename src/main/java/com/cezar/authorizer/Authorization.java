package com.cezar.authorizer;

import java.time.Instant;
import java.util.UUID;

record Authorization(UUID id, UUID accountId, String reference, String currency,
                     long amount, long captured, long released, long refunded, long held,
                     Status status, String declineReason, Instant expiresAt, Instant createdAt) {

    enum Status { AUTHORIZED, CAPTURED, VOIDED, EXPIRED, DECLINED }
}
