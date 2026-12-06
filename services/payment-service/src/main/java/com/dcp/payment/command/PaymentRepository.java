package com.dcp.payment.command;

import com.dcp.payment.domain.PaymentStatus;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * SQL for the payment aggregates. Every method that mutates expects the caller's transaction and the
 * lock order fence → payment → refund attempt (ADR-0008). Times are database times.
 */
@Repository
public class PaymentRepository {

    private final JdbcTemplate jdbc;

    public PaymentRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The transaction timestamp: the time authority for authorization windows. */
    public Instant now() {
        return jdbc.queryForObject("SELECT now()", Timestamp.class).toInstant();
    }

    // ---- fence ------------------------------------------------------------------------------

    public record Fence(UUID orderId, long acceptedGeneration, UUID lastControlOperationId) {
    }

    private static final String FENCE = "SELECT order_id, accepted_generation, last_control_operation_id "
            + "FROM payment_order_fence WHERE order_id = ?";

    public Optional<Fence> lockFence(UUID orderId) {
        return jdbc.query(FENCE + " FOR UPDATE", PaymentRepository::fence, orderId).stream().findFirst();
    }

    public Optional<Fence> findFence(UUID orderId) {
        return jdbc.query(FENCE, PaymentRepository::fence, orderId).stream().findFirst();
    }

    /** Creates the generation-1 fence; false if a concurrent fence created it first. */
    public boolean insertFirstFence(UUID orderId, UUID controlOperationId, UUID sagaId, UUID caseId, String step) {
        return jdbc.update("""
                INSERT INTO payment_order_fence (order_id, accepted_generation, last_control_operation_id,
                                                 fence_saga_id, fence_case_id, fence_step)
                VALUES (?, 1, ?, ?, ?, ?) ON CONFLICT (order_id) DO NOTHING
                """, orderId, controlOperationId, sagaId, caseId, step) == 1;
    }

    public void advanceFence(UUID orderId, long newGeneration, UUID controlOperationId, UUID sagaId, UUID caseId,
                             String step) {
        jdbc.update("""
                UPDATE payment_order_fence SET accepted_generation = ?, last_control_operation_id = ?,
                       fence_saga_id = ?, fence_case_id = ?, fence_step = ?, version = version + 1, updated_at = now()
                WHERE order_id = ?
                """, newGeneration, controlOperationId, sagaId, caseId, step, orderId);
    }

    // ---- payment ----------------------------------------------------------------------------

    public record Payment(UUID id, UUID orderId, UUID customerId, BigDecimal amount, String currency,
                          PaymentStatus status, String failureReason, Instant authorizationExpiresAt,
                          long acceptedGeneration, long version) {
    }

    private static final String PAYMENT_COLUMNS = "id, order_id, customer_id, amount, currency, status, "
            + "failure_reason, authorization_expires_at, accepted_generation, version";

    public Optional<Payment> lockPayment(UUID orderId) {
        return jdbc.query("SELECT " + PAYMENT_COLUMNS + " FROM payment WHERE order_id = ? FOR UPDATE",
                PaymentRepository::payment, orderId).stream().findFirst();
    }

    public Optional<Payment> findPayment(UUID orderId) {
        return jdbc.query("SELECT " + PAYMENT_COLUMNS + " FROM payment WHERE order_id = ?",
                PaymentRepository::payment, orderId).stream().findFirst();
    }

    /** AUTHORIZED payments whose window has passed (database time), locked; others' locks are skipped. */
    public List<Payment> lockExpiredAuthorizations(int limit) {
        return jdbc.query("SELECT " + PAYMENT_COLUMNS + " FROM payment WHERE status = 'AUTHORIZED' "
                + "AND authorization_expires_at <= now() ORDER BY authorization_expires_at LIMIT ? "
                + "FOR UPDATE SKIP LOCKED", PaymentRepository::payment, limit);
    }

    public void insertPayment(UUID id, UUID orderId, UUID customerId, BigDecimal amount, String currency,
                              PaymentStatus status, String failureReason, Duration authorizationTtl,
                              long generation) {
        jdbc.update("""
                INSERT INTO payment (id, order_id, customer_id, amount, currency, status, failure_reason,
                                     authorization_expires_at, accepted_generation)
                VALUES (?, ?, ?, ?, ?, ?, ?, CASE WHEN ?::bigint IS NULL THEN NULL
                        ELSE now() + ?::bigint * interval '1 millisecond' END, ?)
                """, id, orderId, customerId, amount, currency, status.name(), failureReason,
                authorizationTtl == null ? null : authorizationTtl.toMillis(),
                authorizationTtl == null ? null : authorizationTtl.toMillis(), generation);
    }

    /** Applies a state-machine transition (validated by the domain); returns the new version. */
    public long transition(Payment payment, PaymentStatus target, String failureReason) {
        payment.status().transitionTo(target);
        return jdbc.queryForObject("""
                UPDATE payment SET status = ?, failure_reason = ?, version = version + 1, updated_at = now()
                WHERE id = ? AND status = ? RETURNING version
                """, Long.class, target.name(), failureReason, payment.id(), payment.status().name());
    }

    public void setAcceptedGeneration(UUID orderId, long generation) {
        jdbc.update("UPDATE payment SET accepted_generation = ?, version = version + 1, updated_at = now() "
                + "WHERE order_id = ?", generation, orderId);
    }

    public void operation(UUID id, UUID paymentId, String type, UUID refundAttemptId, long generation,
                          String outcome) {
        jdbc.update("INSERT INTO payment_operation (id, payment_id, type, refund_attempt_id, saga_generation, outcome) "
                + "VALUES (?, ?, ?, ?, ?, ?)", id, paymentId, type, refundAttemptId, generation, outcome);
    }

    // ---- refund attempts --------------------------------------------------------------------

    public record RefundAttempt(UUID id, UUID paymentId, UUID orderId, BigDecimal amount, String status,
                                String failureReason, long sagaGeneration, UUID sagaId, String step,
                                String operationKey) {
    }

    private static final String ATTEMPT_COLUMNS = "id, payment_id, order_id, amount, status, failure_reason, "
            + "saga_generation, saga_id, step, operation_key";

    public Optional<RefundAttempt> findAttempt(UUID id) {
        return jdbc.query("SELECT " + ATTEMPT_COLUMNS + " FROM refund_attempt WHERE id = ?",
                PaymentRepository::attempt, id).stream().findFirst();
    }

    public Optional<RefundAttempt> pendingAttempt(UUID paymentId) {
        return jdbc.query("SELECT " + ATTEMPT_COLUMNS + " FROM refund_attempt WHERE payment_id = ? "
                + "AND status = 'PENDING'", PaymentRepository::attempt, paymentId).stream().findFirst();
    }

    public void insertAttempt(UUID id, UUID paymentId, UUID orderId, BigDecimal amount, long generation, UUID sagaId,
                              String step, String operationKey, Duration delay) {
        jdbc.update("""
                INSERT INTO refund_attempt (id, payment_id, order_id, amount, status, saga_generation, saga_id, step,
                                            operation_key, complete_after)
                VALUES (?, ?, ?, ?, 'PENDING', ?, ?, ?, ?, now() + ?::bigint * interval '1 millisecond')
                """, id, paymentId, orderId, amount, generation, sagaId, step, operationKey, delay.toMillis());
    }

    /** Due PENDING attempts' orders (database time); the caller locks fence, payment and attempt in order. */
    /**
     * Pending attempts that are due and owned by the order's accepted generation. An attempt whose
     * order was fenced past it waits until a command of the accepted generation adopts it.
     */
    public List<UUID> dueAttempts(int limit) {
        return jdbc.queryForList("SELECT a.id FROM refund_attempt a JOIN payment_order_fence f "
                + "ON f.order_id = a.order_id WHERE a.status = 'PENDING' AND a.complete_after <= now() "
                + "AND a.saga_generation = f.accepted_generation ORDER BY a.complete_after LIMIT ?", UUID.class, limit);
    }

    /**
     * Transfers a pending attempt to a command of a later generation (the order's accepted one), which
     * the completion then answers. The attempt and its refund are unchanged; only the owner moves.
     */
    public void adoptAttempt(UUID id, long generation, UUID sagaId, String step, String operationKey) {
        int adopted = jdbc.update("UPDATE refund_attempt SET saga_generation = ?, saga_id = ?, step = ?, "
                + "operation_key = ? WHERE id = ? AND status = 'PENDING' AND saga_generation < ?", generation, sagaId,
                step, operationKey, id, generation);
        if (adopted != 1) {
            throw new IllegalStateException("refund attempt " + id + " is not pending below generation " + generation);
        }
    }

    public Optional<RefundAttempt> lockAttempt(UUID id) {
        return jdbc.query("SELECT " + ATTEMPT_COLUMNS + " FROM refund_attempt WHERE id = ? FOR UPDATE",
                PaymentRepository::attempt, id).stream().findFirst();
    }

    public void completeAttempt(UUID id, boolean succeeded, String failureReason) {
        jdbc.update("UPDATE refund_attempt SET status = ?, failure_reason = ?, completed_at = now() "
                + "WHERE id = ? AND status = 'PENDING'", succeeded ? "SUCCEEDED" : "FAILED", failureReason, id);
    }

    // ---- receipts ---------------------------------------------------------------------------

    public record Receipt(UUID id, UUID orderId, long sagaGeneration, UUID sagaId, String step, String operationKey,
                          String commandType, String outcome, String reason, String resultingState,
                          long participantVersion, String replyType, String replyPayload, Instant completedAt) {
    }

    private static final String RECEIPT_COLUMNS = "id, order_id, saga_generation, saga_id, step, operation_key, "
            + "command_type, outcome, reason, resulting_state, participant_version, reply_type, reply_payload::text, "
            + "completed_at";

    public Optional<Receipt> findReceipt(UUID orderId, long generation, UUID sagaId, String step,
                                         String operationKey, String commandType) {
        return jdbc.query("SELECT " + RECEIPT_COLUMNS + " FROM participant_operation_receipt WHERE order_id = ? "
                        + "AND saga_generation = ? AND saga_id IS NOT DISTINCT FROM ? AND step = ? "
                        + "AND operation_key = ? AND command_type = ?",
                PaymentRepository::receipt, orderId, generation, sagaId, step, operationKey, commandType)
                .stream().findFirst();
    }

    public List<Receipt> recentReceipts(UUID orderId, int limit) {
        return jdbc.query("SELECT " + RECEIPT_COLUMNS + " FROM participant_operation_receipt WHERE order_id = ? "
                + "ORDER BY completed_at DESC, id DESC LIMIT ?", PaymentRepository::receipt, orderId, limit);
    }

    public void insertReceipt(Receipt r) {
        insertReceipt(r, "");
    }

    /** Inserts unless this operation identity already has a receipt; the existing one is kept. */
    public boolean insertReceiptIfAbsent(Receipt r) {
        return insertReceipt(r, " ON CONFLICT ON CONSTRAINT receipt_operation DO NOTHING") == 1;
    }

    private int insertReceipt(Receipt r, String onConflict) {
        return jdbc.update("""
                INSERT INTO participant_operation_receipt (id, order_id, saga_generation, saga_id, step, operation_key,
                    command_type, outcome, reason, resulting_state, participant_version, reply_type, reply_payload)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)""" + onConflict, r.id(), r.orderId(),
                r.sagaGeneration(), r.sagaId(), r.step(), r.operationKey(), r.commandType(), r.outcome(), r.reason(),
                r.resultingState(), r.participantVersion(), r.replyType(), r.replyPayload());
    }

    // ---- mapping ----------------------------------------------------------------------------

    private static Fence fence(ResultSet rs, int n) throws SQLException {
        return new Fence(rs.getObject(1, UUID.class), rs.getLong(2), rs.getObject(3, UUID.class));
    }

    private static Payment payment(ResultSet rs, int n) throws SQLException {
        Timestamp expires = rs.getTimestamp(8);
        return new Payment(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                rs.getBigDecimal(4), rs.getString(5), PaymentStatus.valueOf(rs.getString(6)), rs.getString(7),
                expires == null ? null : expires.toInstant(), rs.getLong(9), rs.getLong(10));
    }

    private static RefundAttempt attempt(ResultSet rs, int n) throws SQLException {
        return new RefundAttempt(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                rs.getBigDecimal(4), rs.getString(5), rs.getString(6), rs.getLong(7), rs.getObject(8, UUID.class),
                rs.getString(9), rs.getString(10));
    }

    private static Receipt receipt(ResultSet rs, int n) throws SQLException {
        return new Receipt(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getLong(3),
                rs.getObject(4, UUID.class), rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8),
                rs.getString(9), rs.getString(10), rs.getLong(11), rs.getString(12), rs.getString(13),
                rs.getTimestamp(14).toInstant());
    }
}
