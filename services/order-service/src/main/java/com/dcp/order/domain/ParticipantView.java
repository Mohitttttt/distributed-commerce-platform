package com.dcp.order.domain;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * One participant's authoritative view of an order (PROJECT_SPEC.md §6.8.2 step 3, §6.8.3.1): its
 * accepted generation, the aggregate's state and version, and its recent operation receipts. Built
 * from a status query or from an {@code OrderFenced} snapshot. {@code status} is null when the
 * participant has no payment/reservation for the order.
 */
public record ParticipantView(Step.Participant participant, long acceptedGeneration, UUID lastControlOperationId,
                              String status, Long version, BigDecimal amount, String currency, List<Line> lines,
                              List<Receipt> receipts) {

    public ParticipantView {
        lines = lines == null ? List.of() : List.copyOf(lines);
        receipts = receipts == null ? List.of() : List.copyOf(receipts);
    }

    public record Line(String sku, int quantity) {
    }

    /** An immutable participant operation receipt (§6.8.3.1). */
    public record Receipt(UUID receiptId, long sagaGeneration, UUID sagaId, String step, String operationKey,
                          String commandType, String outcome, String reason, String resultingState,
                          long participantVersion) {
    }

    /** The receipt of exactly this command, if the participant kept one. */
    public Optional<Receipt> receiptFor(long generation, UUID sagaId, Step step, String operationKey) {
        return receipts.stream().filter(r -> r.sagaGeneration() == generation && sagaId.equals(r.sagaId())
                && step.name().equals(r.step()) && operationKey.equals(r.operationKey())).findFirst();
    }
}
