package com.dcp.order.domain;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Receipt-based reconstruction of a lost reply (PROJECT_SPEC.md §6.8.3.1): which command type a
 * step issues and which receipt outcomes (the reply the participant recorded) are definitive.
 * Anything else (a stale-generation rejection, a refusal, an unknown outcome) is not evidence.
 */
public final class StepReceipts {

    private record Kind(String commandType, String success, String failure) {
    }

    private static final Map<Step, Kind> KINDS = Map.of(
            Step.RESERVE_INVENTORY, new Kind("ReserveInventory", "InventoryReserved", "InventoryReservationFailed"),
            Step.AUTHORIZE_PAYMENT, new Kind("AuthorizePayment", "PaymentAuthorized", "PaymentDeclined"),
            Step.COMMIT_INVENTORY, new Kind("CommitInventory", "InventoryCommitted", "InventoryCommitFailed"),
            Step.CAPTURE_PAYMENT, new Kind("CapturePayment", "PaymentCaptured", "PaymentCaptureFailed"),
            Step.RELEASE_INVENTORY, new Kind("ReleaseInventory", "InventoryReleased", null),
            Step.RESTOCK_INVENTORY, new Kind("RestockInventory", "InventoryRestocked", null),
            Step.VOID_PAYMENT, new Kind("VoidPayment", "PaymentVoided", "PaymentVoidRejected"),
            Step.REFUND_PAYMENT, new Kind("RefundPayment", "PaymentRefunded", "PaymentRefundFailed"));

    private StepReceipts() {
    }

    public static String commandType(Step step) {
        Kind kind = KINDS.get(step);
        return kind == null ? null : kind.commandType();
    }

    /**
     * The step outcome a receipt proves, or empty when it proves nothing: wrong command type, an
     * outcome that is not this command's definitive reply, or a resulting state inconsistent with the
     * participant's current state (§6.8.3.1 (b), (c)).
     */
    public static Optional<StepStatus> proven(Step step, ParticipantView.Receipt receipt, String currentState) {
        Kind kind = KINDS.get(step);
        if (kind == null || !kind.commandType().equals(receipt.commandType())) {
            return Optional.empty();
        }
        if (kind.success().equals(receipt.outcome())) {
            return consistent(step, receipt.resultingState(), currentState) ? Optional.of(StepStatus.SUCCEEDED)
                    : Optional.empty();
        }
        if (receipt.outcome().equals(kind.failure())) {
            return Optional.of(StepStatus.FAILED);
        }
        return Optional.empty();
    }

    /** States only a later command of the same order can produce from a success's resulting state. */
    private static final Map<Step, Map<String, Set<String>>> LATER = Map.of(
            Step.RESERVE_INVENTORY, Map.of("RESERVED", Set.of("COMMITTED", "RELEASED", "EXPIRED", "RESTOCKED")),
            Step.COMMIT_INVENTORY, Map.of("COMMITTED", Set.of("RESTOCKED")),
            Step.AUTHORIZE_PAYMENT, Map.of("AUTHORIZED", Set.of("CAPTURED", "VOIDED", "EXPIRED", "REFUND_PENDING",
                    "REFUND_FAILED", "REFUNDED")),
            Step.CAPTURE_PAYMENT, Map.of("CAPTURED", Set.of("REFUND_PENDING", "REFUND_FAILED", "REFUNDED")));

    /**
     * The state the success left behind is the participant's current state, or one that only a later
     * command of the same order could have produced from it (the receipt is then still exact, and the
     * later command is checked on its own step).
     */
    static boolean consistent(Step step, String resultingState, String currentState) {
        if (resultingState == null || currentState == null) {
            return false;
        }
        return resultingState.equals(currentState) || LATER.getOrDefault(step, Map.of())
                .getOrDefault(resultingState, Set.of()).contains(currentState);
    }
}
