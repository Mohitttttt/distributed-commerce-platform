package com.dcp.order.domain;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Saga timing configuration (PROJECT_SPEC.md §6.7), validated when constructed so that a
 * misconfigured service refuses to start (§6.7 rule 2, R9). Durations only: every deadline is
 * computed and compared in database time (§6.7.1); the lease check takes the database "now" as a
 * parameter.
 */
public record SagaTimings(Duration stepTimeout, int maxStepAttempts, Duration preCommitDeadline,
                          Duration outcomeResolutionWindow, Duration compensationRetryWindow,
                          Duration safetyMargin, Duration commitLeaseMargin, Duration maxClockSkew,
                          Duration authorizationTtl, Duration claimTtl, Duration statusQueryTimeout) {

    public SagaTimings {
        Objects.requireNonNull(stepTimeout, "stepTimeout");
        Objects.requireNonNull(preCommitDeadline, "preCommitDeadline");
        Objects.requireNonNull(outcomeResolutionWindow, "outcomeResolutionWindow");
        Objects.requireNonNull(compensationRetryWindow, "compensationRetryWindow");
        Objects.requireNonNull(safetyMargin, "safetyMargin");
        Objects.requireNonNull(commitLeaseMargin, "commitLeaseMargin");
        Objects.requireNonNull(maxClockSkew, "maxClockSkew");
        Objects.requireNonNull(authorizationTtl, "authorizationTtl");
        Objects.requireNonNull(claimTtl, "claimTtl");
        Objects.requireNonNull(statusQueryTimeout, "statusQueryTimeout");
        List<String> violations = new ArrayList<>();
        if (!stepTimeout.isPositive()) {
            violations.add("step-timeout must be positive");
        }
        if (maxStepAttempts < 1) {
            violations.add("max-step-attempts must be at least 1");
        }
        if (maxClockSkew.isNegative() || commitLeaseMargin.isNegative()) {
            violations.add("max-clock-skew and commit-lease-margin must not be negative");
        }
        Duration requiredCommitLease = stepTimeout.multipliedBy(maxStepAttempts).plus(maxClockSkew)
                .plus(commitLeaseMargin);
        if (safetyMargin.compareTo(requiredCommitLease) < 0) {
            violations.add("safety-margin (" + safetyMargin + ") must be >= required-commit-lease ("
                    + requiredCommitLease + ")");
        }
        if (preCommitDeadline.compareTo(stepTimeout.multipliedBy(2L * maxStepAttempts)) < 0) {
            violations.add("pre-commit-deadline (" + preCommitDeadline + ") must be >= 2 x step-timeout x "
                    + "max-step-attempts (" + stepTimeout.multipliedBy(2L * maxStepAttempts) + ")");
        }
        if (authorizationTtl.compareTo(preCommitDeadline.plus(safetyMargin).plus(outcomeResolutionWindow)) <= 0) {
            violations.add("authorization-ttl (" + authorizationTtl + ") must be > pre-commit-deadline + "
                    + "safety-margin + outcome-resolution-window");
        }
        if (claimTtl.compareTo(statusQueryTimeout.multipliedBy(2)) <= 0) {
            violations.add("claim-ttl (" + claimTtl + ") must be > 2 x status-query-timeout ("
                    + statusQueryTimeout.multipliedBy(2) + ")");
        }
        if (!compensationRetryWindow.isPositive() || !outcomeResolutionWindow.isPositive()) {
            violations.add("outcome-resolution-window and compensation-retry-window must be positive");
        }
        if (!violations.isEmpty()) {
            throw new IllegalArgumentException("Invalid saga timing configuration: " + String.join("; ", violations));
        }
    }

    /** {@code step-timeout × max-step-attempts + max-clock-skew + commit-lease-margin} (§6.7.2). */
    public Duration requiredCommitLease() {
        return stepTimeout.multipliedBy(maxStepAttempts).plus(maxClockSkew).plus(commitLeaseMargin);
    }

    /** The reservation lease measured from order creation: pre-commit deadline + safety margin (R9). */
    public Duration leaseAfterCreation() {
        return preCommitDeadline.plus(safetyMargin);
    }

    /**
     * Whether the remaining lease allows the first {@code CommitInventory} (§6.7.2). Both instants
     * come from the database.
     */
    public boolean leaseSufficientForCommit(Instant leaseExpiresAt, Instant databaseNow) {
        return Duration.between(databaseNow, leaseExpiresAt).compareTo(requiredCommitLease()) >= 0;
    }

    /**
     * Compensation re-issue delay (F14): exponential in the attempt number, capped at eight step
     * timeouts, plus up to 20 % jitter supplied by the caller in [0, 1).
     */
    public Duration compensationBackoff(int attempts, double jitter) {
        int exponent = Math.min(Math.max(attempts - 1, 0), 3);
        Duration base = stepTimeout.multipliedBy(1L << exponent);
        return base.plusMillis((long) (base.toMillis() * 0.2 * Math.max(0, Math.min(jitter, 0.999))));
    }
}
