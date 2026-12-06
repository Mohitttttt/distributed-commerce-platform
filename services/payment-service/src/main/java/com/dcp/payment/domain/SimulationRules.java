package com.dcp.payment.domain;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.Set;

/**
 * Deterministic payment simulation (PROJECT_SPEC.md §4.6): an amount above the limit is declined
 * with {@code LIMIT_EXCEEDED}; configured magic amounts decline with {@code INSUFFICIENT_FUNDS}, fail
 * the capture permanently or fail the refund permanently. Everything else succeeds.
 */
public record SimulationRules(BigDecimal limit, Set<BigDecimal> declineAmounts, Set<BigDecimal> captureFailAmounts,
                              Set<BigDecimal> refundFailAmounts) {

    public static final String LIMIT_EXCEEDED = "LIMIT_EXCEEDED";
    public static final String INSUFFICIENT_FUNDS = "INSUFFICIENT_FUNDS";
    public static final String CAPTURE_DECLINED = "CAPTURE_DECLINED";
    public static final String REFUND_DECLINED = "REFUND_DECLINED";

    public SimulationRules {
        if (limit == null || limit.signum() <= 0) {
            throw new IllegalArgumentException("dcp.payment.simulation.limit must be positive");
        }
        declineAmounts = normalize(declineAmounts);
        captureFailAmounts = normalize(captureFailAmounts);
        refundFailAmounts = normalize(refundFailAmounts);
    }

    /** The decline reason for an authorization of this amount, if it is declined. */
    public Optional<String> authorizationDecline(BigDecimal amount) {
        if (amount.compareTo(limit) > 0) {
            return Optional.of(LIMIT_EXCEEDED);
        }
        return contains(declineAmounts, amount) ? Optional.of(INSUFFICIENT_FUNDS) : Optional.empty();
    }

    public Optional<String> captureFailure(BigDecimal amount) {
        return contains(captureFailAmounts, amount) ? Optional.of(CAPTURE_DECLINED) : Optional.empty();
    }

    public Optional<String> refundFailure(BigDecimal amount) {
        return contains(refundFailAmounts, amount) ? Optional.of(REFUND_DECLINED) : Optional.empty();
    }

    private static boolean contains(Set<BigDecimal> amounts, BigDecimal amount) {
        return amounts.stream().anyMatch(a -> a.compareTo(amount) == 0);
    }

    private static Set<BigDecimal> normalize(Set<BigDecimal> amounts) {
        return amounts == null ? Set.of() : Set.copyOf(amounts);
    }
}
