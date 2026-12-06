package com.dcp.order.domain;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * Why a saga started (PROJECT_SPEC.md §5.2.2, §6.2.2). For a handoff to cancellation the trigger
 * must be valid for the order's state at the handoff.
 */
public enum Trigger {
    ORDER_PLACED,
    CUSTOMER_CANCEL,
    PRE_COMMIT_DEADLINE,
    RESERVE_ATTEMPTS_EXHAUSTED,
    RESERVATION_EXPIRED,
    PAYMENT_DECLINED,
    AUTHORIZE_ATTEMPTS_EXHAUSTED,
    COMMIT_FAILED,
    INSUFFICIENT_LEASE,
    CAPTURE_FAILED,
    RECONCILIATION_DECISION,
    OPERATOR_HANDOFF,
    INVARIANT_REPAIR,
    OPERATOR_ASSIGNED,
    ADMIN_REFUND;

    private static final Map<OrderStatus, Set<Trigger>> HANDOFF_TRIGGERS = Map.of(
            OrderStatus.PENDING, EnumSet.of(CUSTOMER_CANCEL, PRE_COMMIT_DEADLINE, RESERVE_ATTEMPTS_EXHAUSTED,
                    RESERVATION_EXPIRED, RECONCILIATION_DECISION, OPERATOR_HANDOFF),
            OrderStatus.INVENTORY_RESERVED, EnumSet.of(PAYMENT_DECLINED, CUSTOMER_CANCEL, PRE_COMMIT_DEADLINE,
                    AUTHORIZE_ATTEMPTS_EXHAUSTED, RESERVATION_EXPIRED, RECONCILIATION_DECISION, OPERATOR_HANDOFF),
            OrderStatus.PAYMENT_AUTHORIZED, EnumSet.of(COMMIT_FAILED, INSUFFICIENT_LEASE, RECONCILIATION_DECISION,
                    OPERATOR_HANDOFF),
            OrderStatus.INVENTORY_COMMITTED, EnumSet.of(CAPTURE_FAILED, RECONCILIATION_DECISION, OPERATOR_HANDOFF));

    /** True when this trigger may hand off a placement whose order is in {@code state}. */
    public boolean handsOffFrom(OrderStatus state) {
        return HANDOFF_TRIGGERS.getOrDefault(state, Set.of()).contains(this);
    }
}
