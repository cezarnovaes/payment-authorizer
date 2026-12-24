package com.cezar.authorizer;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Runs in every replica at the same time, with no leader: the queries themselves share the work. */
@Component
class Jobs {

    private final Authorizations authorizations;
    private final Idempotency idempotency;
    private final Counter expired;

    Jobs(Authorizations authorizations, Idempotency idempotency, MeterRegistry metrics) {
        this.authorizations = authorizations;
        this.idempotency = idempotency;
        this.expired = metrics.counter("authorizer.operations", "operation", "expire", "outcome", "ok");
        // Asks the database at every scrape instead of remembering a value: a job that died would freeze it at zero
        Gauge.builder("authorizer.expiry.overdue", authorizations, Authorizations::overdueSeconds)
                .baseUnit("seconds")
                .register(metrics);
    }

    @Scheduled(initialDelayString = "${authorizer.expiry-interval}", fixedDelayString = "${authorizer.expiry-interval}")
    void expireHolds() {
        while (authorizations.expireNext()) {
            expired.increment();
        }
    }

    @Scheduled(initialDelayString = "10m", fixedDelayString = "10m")
    void deleteOldKeys() {
        idempotency.deleteOldKeys();
    }
}
