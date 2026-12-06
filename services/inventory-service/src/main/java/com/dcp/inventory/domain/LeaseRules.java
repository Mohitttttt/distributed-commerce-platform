package com.dcp.inventory.domain;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * Lease validation for {@code ReserveInventory} (§6.7 rule 1). {@code databaseNow} is the
 * transaction time read from PostgreSQL; the domain never reads a clock itself (§6.7.1).
 */
public final class LeaseRules {

    public static final String INVALID_LEASE = "INVALID_LEASE";

    private LeaseRules() {
    }

    /** Empty when the lease is acceptable, otherwise the failure reason. */
    public static Optional<String> validate(Instant leaseExpiresAt, Instant databaseNow, Duration maxLease) {
        if (leaseExpiresAt == null || !leaseExpiresAt.isAfter(databaseNow)
                || leaseExpiresAt.isAfter(databaseNow.plus(maxLease))) {
            return Optional.of(INVALID_LEASE);
        }
        return Optional.empty();
    }
}
