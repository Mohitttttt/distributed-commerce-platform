package com.dcp.payment.domain;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * The payment state machine (PROJECT_SPEC.md §5.3). Every transition the service applies goes
 * through {@link #transitionTo}; anything not in the diagram is refused.
 */
public enum PaymentStatus {

    AUTHORIZED, DECLINED, VOIDED, EXPIRED, CAPTURED, REFUND_PENDING, REFUND_FAILED, REFUNDED;

    private static final Map<PaymentStatus, Set<PaymentStatus>> NEXT = Map.of(
            AUTHORIZED, EnumSet.of(CAPTURED, VOIDED, EXPIRED),
            CAPTURED, EnumSet.of(REFUND_PENDING),
            REFUND_PENDING, EnumSet.of(REFUNDED, REFUND_FAILED),
            REFUND_FAILED, EnumSet.of(REFUND_PENDING));

    /** States in which no funds are held (group P0 of §6.8.4, together with "no payment"). */
    public static final Set<PaymentStatus> NO_FUNDS = EnumSet.of(DECLINED, VOIDED, EXPIRED);

    /** States in which the money was taken (captured, or being / failed to be returned). */
    public static final Set<PaymentStatus> FUNDS_TAKEN = EnumSet.of(CAPTURED, REFUND_PENDING, REFUND_FAILED);

    public PaymentStatus transitionTo(PaymentStatus target) {
        if (!NEXT.getOrDefault(this, Set.of()).contains(target)) {
            throw new IllegalStateException("Payment cannot move from " + this + " to " + target);
        }
        return target;
    }

    public boolean isFinal() {
        return this == DECLINED || this == VOIDED || this == EXPIRED || this == REFUNDED;
    }
}
