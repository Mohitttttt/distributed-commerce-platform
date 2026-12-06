package com.dcp.order.domain;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * The order's business lifecycle (PROJECT_SPEC.md §5.2) with the ownership matrix (§5.2.1): every
 * state has exactly one owning saga type, and a transition is legal only for the saga that owns its
 * source state. Ownership transfers (§5.2.2) are the only transitions that cross owners.
 */
public enum OrderStatus {
    PENDING(SagaType.PLACEMENT, false),
    INVENTORY_RESERVED(SagaType.PLACEMENT, false),
    PAYMENT_AUTHORIZED(SagaType.PLACEMENT, false),
    INVENTORY_COMMITTED(SagaType.PLACEMENT, false),
    CONFIRMED(SagaType.PLACEMENT, false),
    REJECTED(SagaType.PLACEMENT, true),
    CANCELLING(SagaType.CANCELLATION, false),
    CANCELLED(SagaType.CANCELLATION, true),
    REFUND_PENDING(SagaType.REFUND, false),
    REFUNDED(SagaType.REFUND, true);

    private static final Map<OrderStatus, Set<OrderStatus>> SAGA_TRANSITIONS = Map.of(
            PENDING, EnumSet.of(INVENTORY_RESERVED, REJECTED),
            INVENTORY_RESERVED, EnumSet.of(PAYMENT_AUTHORIZED),
            PAYMENT_AUTHORIZED, EnumSet.of(INVENTORY_COMMITTED),
            INVENTORY_COMMITTED, EnumSet.of(CONFIRMED),
            CANCELLING, EnumSet.of(CANCELLED),
            REFUND_PENDING, EnumSet.of(REFUNDED));

    /** Placement-owned, non-final states: the sources of a handoff to cancellation (§5.2.2). */
    public static final Set<OrderStatus> HANDOFF_SOURCES = EnumSet.of(PENDING, INVENTORY_RESERVED,
            PAYMENT_AUTHORIZED, INVENTORY_COMMITTED);

    private final SagaType owner;
    private final boolean terminal;

    OrderStatus(SagaType owner, boolean terminal) {
        this.owner = owner;
        this.terminal = terminal;
    }

    public SagaType owner() {
        return owner;
    }

    /** No transition of any kind leaves this state. ({@code CONFIRMED} is final unless refunded.) */
    public boolean isTerminal() {
        return terminal;
    }

    /**
     * Validates a transition made by a running saga of {@code actor} type. Ownership transfers are
     * validated by {@link Succession}, never here.
     *
     * @throws IllegalStateException when the actor does not own this state or the transition is not
     *                               in the state machine
     */
    public OrderStatus transitionTo(OrderStatus target, SagaType actor) {
        if (owner != actor) {
            throw new IllegalStateException("A " + actor + " saga cannot move an order out of " + this
                    + " (owned by " + owner + ")");
        }
        if (!SAGA_TRANSITIONS.getOrDefault(this, Set.of()).contains(target)) {
            throw new IllegalStateException("No order transition " + this + " -> " + target);
        }
        return target;
    }
}
