package com.dcp.events.inventory;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Inventory commands (Order → Inventory) and replies (Inventory → Order), schema version 1
 * (PROJECT_SPEC.md §6.3, docs/events.md). Every business command carries {@code orderId},
 * {@code sagaId}, {@code step}, {@code sagaGeneration} and a stable {@code operationKey}; replies
 * echo them.
 */
public final class InventoryMessages {

    private InventoryMessages() {
    }

    // ---- commands -------------------------------------------------------------------------

    /** Advances the per-order generation by exactly one. Exactly one of sagaId/caseId is set. */
    public record FenceOrder(UUID orderId, long expectedPreviousGeneration, long newGeneration,
                             UUID controlOperationId, UUID sagaId, UUID caseId, String step) {
    }

    public record ReserveInventory(UUID orderId, UUID sagaId, String step, long sagaGeneration, String operationKey,
                                   List<Line> lines, Instant leaseExpiresAt) {
    }

    public record CommitInventory(UUID orderId, UUID sagaId, String step, long sagaGeneration, String operationKey) {
    }

    public record ReleaseInventory(UUID orderId, UUID sagaId, String step, long sagaGeneration, String operationKey) {
    }

    public record RestockInventory(UUID orderId, UUID sagaId, String step, long sagaGeneration, String operationKey) {
    }

    public record Line(String sku, int quantity) {
    }

    // ---- replies --------------------------------------------------------------------------

    public record OrderFenced(String participant, UUID orderId, UUID controlOperationId, UUID sagaId, UUID caseId,
                              String step, long acceptedGeneration, InventorySnapshot snapshot) {
    }

    /** Reasons: GENERATION_MISMATCH, INVALID_GENERATION, OPERATION_MISMATCH. */
    public record OrderFenceRejected(String participant, UUID orderId, UUID controlOperationId, UUID sagaId,
                                     UUID caseId, String step, String reason, long acceptedGeneration) {
    }

    public record InventoryReserved(UUID orderId, UUID sagaId, String step, long sagaGeneration, String operationKey,
                                    UUID reservationId, Instant leaseExpiresAt, List<Line> lines) {
    }

    /** Reasons: INSUFFICIENT_STOCK, UNKNOWN_SKU, ORDER_RELEASED, RESERVATION_EXISTS, INVALID_LEASE, INVALID_LINES. */
    public record InventoryReservationFailed(UUID orderId, UUID sagaId, String step, long sagaGeneration,
                                             String operationKey, String reason, List<LineFailure> lineFailures) {
    }

    public record LineFailure(String sku, int requested, int available, String reason) {
    }

    public record InventoryCommitted(UUID orderId, UUID sagaId, String step, long sagaGeneration, String operationKey,
                                     UUID reservationId) {
    }

    /** Reasons: RESERVATION_EXPIRED, RESERVATION_RELEASED, RESERVATION_NOT_FOUND. */
    public record InventoryCommitFailed(UUID orderId, UUID sagaId, String step, long sagaGeneration,
                                        String operationKey, String reason) {
    }

    public record InventoryReleased(UUID orderId, UUID sagaId, String step, long sagaGeneration, String operationKey,
                                    String resultingStatus) {
    }

    public record InventoryRestocked(UUID orderId, UUID sagaId, String step, long sagaGeneration,
                                     String operationKey, UUID reservationId) {
    }

    /** A business command whose generation is not the order's accepted generation; nothing was changed. */
    public record StaleSagaCommandRejected(String participant, UUID orderId, UUID sagaId, String step,
                                           long sagaGeneration, String operationKey, String commandType,
                                           long acceptedGeneration) {
    }

    /** Informational (§6.5): the sweeper expired a reservation whose lease had passed. */
    public record InventoryReservationExpired(UUID orderId, UUID reservationId, long acceptedGeneration,
                                              Instant leaseExpiresAt) {
    }

    // ---- snapshot -------------------------------------------------------------------------

    /** Inventory's view of one order: fence generation, reservation and recent operation receipts (§6.8.3.1). */
    public record InventorySnapshot(UUID orderId, long acceptedGeneration, UUID lastControlOperationId,
                                    ReservationState reservation, List<Receipt> receipts) {
    }

    public record ReservationState(UUID reservationId, String status, long version, long acceptedGeneration,
                                   Instant leaseExpiresAt, List<Line> lines) {
    }

    public record Receipt(UUID receiptId, long sagaGeneration, UUID sagaId, String step, String operationKey,
                          String commandType, String outcome, String reason, String resultingState,
                          long participantVersion, Instant completedAt) {
    }
}
