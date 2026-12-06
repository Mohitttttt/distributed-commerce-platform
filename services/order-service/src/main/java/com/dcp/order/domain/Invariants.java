package com.dcp.order.domain;

import java.util.Optional;
import java.util.Set;

/**
 * The final-state invariants I1–I4 (PROJECT_SPEC.md §5.2.4) over the participants' states; null
 * means "none". Used by the invariant sweep (§6.8.6) and by fence-only {@code CLOSE} (§6.8.5).
 */
public final class Invariants {

    private static final Set<String> I2_PAYMENT = Set.of("DECLINED", "VOIDED", "EXPIRED", "REFUNDED");
    private static final Set<String> I2_RESERVATION = Set.of("FAILED", "RELEASED", "EXPIRED", "RESTOCKED");

    private Invariants() {
    }

    /** The invariant a final order violates ({@code I1}…{@code I4}), or empty when it holds. */
    public static Optional<String> violated(OrderStatus order, String payment, String reservation) {
        boolean holds = switch (order) {
            case CONFIRMED -> "CAPTURED".equals(payment) && "COMMITTED".equals(reservation);
            case CANCELLED -> (payment == null || I2_PAYMENT.contains(payment))
                    && (reservation == null || I2_RESERVATION.contains(reservation));
            case REJECTED -> payment == null && (reservation == null || "FAILED".equals(reservation));
            case REFUNDED -> "REFUNDED".equals(payment) && "RESTOCKED".equals(reservation);
            default -> throw new IllegalArgumentException(order + " is not a final state");
        };
        if (holds) {
            return Optional.empty();
        }
        return Optional.of(switch (order) {
            case CONFIRMED -> "I1";
            case CANCELLED -> "I2";
            case REJECTED -> "I3";
            default -> "I4";
        });
    }
}
