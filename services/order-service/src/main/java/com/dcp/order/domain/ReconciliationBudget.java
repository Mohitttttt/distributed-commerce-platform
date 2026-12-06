package com.dcp.order.domain;

import java.time.Duration;

/**
 * Loop protection and pacing of automatic reconciliation (PROJECT_SPEC.md §6.7, F30).
 *
 * @param maxAutoAttempts  automatic attempts per case before {@code AUTO_RESOLUTION_EXHAUSTED}
 * @param backoffInitial   delay after the first failed attempt
 * @param backoffMax       cap of the doubling delay
 * @param maxCasesPerOrder cases one order may open within 24 h before the next goes to an operator
 */
public record ReconciliationBudget(int maxAutoAttempts, Duration backoffInitial, Duration backoffMax,
                                   int maxCasesPerOrder) {

    public ReconciliationBudget {
        if (maxAutoAttempts < 1 || maxCasesPerOrder < 1 || !backoffInitial.isPositive()
                || backoffMax.compareTo(backoffInitial) < 0) {
            throw new IllegalArgumentException("Invalid reconciliation budget");
        }
    }

    /** Delay before automatic attempt {@code attempts + 1}: initial × 2^(attempts − 1), capped. */
    public Duration backoff(int attempts) {
        int doublings = Math.max(0, Math.min(attempts - 1, 30));
        Duration delay = backoffInitial.multipliedBy(1L << doublings);
        return delay.compareTo(backoffMax) > 0 ? backoffMax : delay;
    }
}
