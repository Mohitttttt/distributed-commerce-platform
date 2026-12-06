package com.dcp.order.domain;

/**
 * The normal handoff of a placement to cancellation (PROJECT_SPEC.md §5.2.2, §6.2.2): its guards,
 * checked before the single handoff transaction changes anything. Refund succession, repairs and
 * operator assignment arrive with reconciliation (Phase 5).
 */
public final class Succession {

    private Succession() {
    }

    /**
     * @throws IllegalStateException when the order, the placement or the trigger does not allow a
     *                               handoff
     */
    public static void requireHandoff(OrderStatus order, SagaType activeType, SagaStatus activeStatus,
                                      Trigger trigger) {
        if (activeType != SagaType.PLACEMENT || !activeStatus.isActive() || activeStatus == SagaStatus.QUARANTINED) {
            throw new IllegalStateException("Only an active PLACEMENT saga can be handed off, not " + activeType
                    + " " + activeStatus);
        }
        if (!OrderStatus.HANDOFF_SOURCES.contains(order)) {
            throw new IllegalStateException("An order in " + order + " cannot be handed off to cancellation");
        }
        if (!trigger.handsOffFrom(order)) {
            throw new IllegalStateException("Trigger " + trigger + " cannot hand off an order in " + order);
        }
    }
}
