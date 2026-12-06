package com.dcp.events.payment;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Payment saga commands, replies and the fence snapshot (PROJECT_SPEC.md §4.6, §6.3). Every business
 * command carries {@code orderId}, {@code sagaId}, {@code step}, {@code sagaGeneration} and a stable
 * {@code operationKey}; replies echo them. The fence messages have the same wire shape as
 * Inventory's, with a payment snapshot.
 */
public final class PaymentMessages {

    private PaymentMessages() {
    }

    // ---- commands -------------------------------------------------------------------------

    public record FenceOrder(UUID orderId, long expectedPreviousGeneration, long newGeneration,
                             UUID controlOperationId, UUID sagaId, UUID caseId, String step) {
    }

    public record AuthorizePayment(UUID orderId, UUID sagaId, String step, long sagaGeneration, String operationKey,
                                   UUID customerId, BigDecimal amount, String currency) {
    }

    public record CapturePayment(UUID orderId, UUID sagaId, String step, long sagaGeneration, String operationKey) {
    }

    public record VoidPayment(UUID orderId, UUID sagaId, String step, long sagaGeneration, String operationKey) {
    }

    public record RefundPayment(UUID orderId, UUID sagaId, String step, long sagaGeneration, String operationKey,
                                BigDecimal amount, String currency, UUID refundAttemptId) {
    }

    // ---- replies --------------------------------------------------------------------------

    public record OrderFenced(String participant, UUID orderId, UUID controlOperationId, UUID sagaId, UUID caseId,
                              String step, long acceptedGeneration, PaymentSnapshot snapshot) {
    }

    public record OrderFenceRejected(String participant, UUID orderId, UUID controlOperationId, UUID sagaId,
                                     UUID caseId, String step, String reason, long acceptedGeneration) {
    }

    public record PaymentAuthorized(UUID orderId, UUID sagaId, String step, long sagaGeneration, String operationKey,
                                    UUID paymentId, Instant authorizationExpiresAt) {
    }

    public record PaymentDeclined(UUID orderId, UUID sagaId, String step, long sagaGeneration, String operationKey,
                                  String reason) {
    }

    public record PaymentCaptured(UUID orderId, UUID sagaId, String step, long sagaGeneration, String operationKey,
                                  UUID paymentId) {
    }

    public record PaymentCaptureFailed(UUID orderId, UUID sagaId, String step, long sagaGeneration,
                                       String operationKey, String reason) {
    }

    public record PaymentVoided(UUID orderId, UUID sagaId, String step, long sagaGeneration, String operationKey,
                                String resultingStatus) {
    }

    public record PaymentVoidRejected(UUID orderId, UUID sagaId, String step, long sagaGeneration,
                                      String operationKey, String reason) {
    }

    public record PaymentRefunded(UUID orderId, UUID sagaId, String step, long sagaGeneration, String operationKey,
                                  UUID refundAttemptId) {
    }

    public record PaymentRefundFailed(UUID orderId, UUID sagaId, String step, long sagaGeneration,
                                      String operationKey, UUID refundAttemptId, String reason) {
    }

    public record StaleSagaCommandRejected(String participant, UUID orderId, UUID sagaId, String step,
                                           long sagaGeneration, String operationKey, String commandType,
                                           long acceptedGeneration) {
    }

    // ---- snapshot -------------------------------------------------------------------------

    public record PaymentSnapshot(UUID orderId, long acceptedGeneration, UUID lastControlOperationId,
                                  PaymentState payment, List<Receipt> receipts) {
    }

    public record PaymentState(UUID paymentId, String status, long version, long acceptedGeneration,
                               BigDecimal amount, String currency, Instant authorizationExpiresAt) {
    }

    public record Receipt(UUID receiptId, long sagaGeneration, UUID sagaId, String step, String operationKey,
                          String commandType, String outcome, String reason, String resultingState,
                          long participantVersion, Instant completedAt) {
    }
}
