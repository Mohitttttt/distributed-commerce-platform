package com.dcp.order.domain;

import java.util.Map;
import java.util.Set;

/**
 * Compensation-step derivation for a cancellation (PROJECT_SPEC.md §6.2.5), done only after both
 * successor-generation fence acknowledgements. It combines the predecessor's recorded steps with the
 * participants' fence snapshots: an old-generation command that committed before the fence is
 * visible only in the snapshot (F36), so a held reservation or payment found there is compensated
 * even when the predecessor never saw its reply.
 *
 * @param inventory {@code RESTOCK_INVENTORY} or {@code RELEASE_INVENTORY} (tombstone-safe)
 * @param payment   {@code REFUND_PAYMENT}, {@code VOID_PAYMENT}, or null when not required
 */
public record CompensationPlan(Step inventory, Step payment) {

    private static final Set<String> PAYMENT_TAKEN = Set.of("CAPTURED", "REFUND_PENDING", "REFUND_FAILED");

    /**
     * @param predecessorSteps     the handed-off saga's step statuses (missing = never armed)
     * @param authorizeIssued      whether {@code AUTHORIZE_PAYMENT} was ever issued
     * @param reservationStatus    the reservation status in Inventory's fence snapshot, or null
     * @param paymentStatus        the payment status in Payment's fence snapshot, or null
     */
    public static CompensationPlan derive(Map<Step, StepStatus> predecessorSteps, boolean authorizeIssued,
                                          String reservationStatus, String paymentStatus) {
        boolean committed = predecessorSteps.get(Step.COMMIT_INVENTORY) == StepStatus.SUCCEEDED
                || "COMMITTED".equals(reservationStatus);
        boolean captured = predecessorSteps.get(Step.CAPTURE_PAYMENT) == StepStatus.SUCCEEDED
                || (paymentStatus != null && PAYMENT_TAKEN.contains(paymentStatus));
        Step inventory = committed ? Step.RESTOCK_INVENTORY : Step.RELEASE_INVENTORY;
        Step payment;
        if (captured) {
            payment = Step.REFUND_PAYMENT;
        } else if (authorizeIssued || paymentStatus != null) {
            // Any payment record (or an authorization that may still land) is voided; a void of an
            // unknown order leaves a tombstone, so a late authorization is declined.
            payment = Step.VOID_PAYMENT;
        } else {
            payment = null;
        }
        return new CompensationPlan(inventory, payment);
    }
}
