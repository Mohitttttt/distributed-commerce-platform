package com.dcp.inventory.command;

import com.dcp.events.inventory.InventoryMessages.Line;
import com.dcp.events.inventory.InventoryMessages.LineFailure;
import com.dcp.inventory.domain.ReservationStatus;
import com.dcp.inventory.domain.StockLevel;
import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * SQL for the inventory aggregates. Every method that mutates expects the caller's transaction and
 * the lock order fence → reservation → stock (by SKU) (ADR-0006). Times are database times.
 */
@Repository
public class InventoryRepository {

    private final JdbcTemplate jdbc;

    public InventoryRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The transaction timestamp: the time authority for leases (§6.7.1). */
    public Instant now() {
        return jdbc.queryForObject("SELECT now()", Timestamp.class).toInstant();
    }

    // ---- fence ------------------------------------------------------------------------------

    public record Fence(UUID orderId, long acceptedGeneration, UUID lastControlOperationId) {
    }

    public Optional<Fence> lockFence(UUID orderId) {
        return jdbc.query("SELECT order_id, accepted_generation, last_control_operation_id FROM order_fence "
                        + "WHERE order_id = ? FOR UPDATE",
                (rs, n) -> new Fence(rs.getObject(1, UUID.class), rs.getLong(2), rs.getObject(3, UUID.class)),
                orderId).stream().findFirst();
    }

    public Optional<Fence> findFence(UUID orderId) {
        return jdbc.query("SELECT order_id, accepted_generation, last_control_operation_id FROM order_fence "
                        + "WHERE order_id = ?",
                (rs, n) -> new Fence(rs.getObject(1, UUID.class), rs.getLong(2), rs.getObject(3, UUID.class)),
                orderId).stream().findFirst();
    }

    /** Creates the generation-1 fence; false if a concurrent fence created it first. */
    public boolean insertFirstFence(UUID orderId, UUID controlOperationId, UUID sagaId, UUID caseId, String step) {
        return jdbc.update("""
                INSERT INTO order_fence (order_id, accepted_generation, last_control_operation_id, fence_saga_id,
                                         fence_case_id, fence_step)
                VALUES (?, 1, ?, ?, ?, ?) ON CONFLICT (order_id) DO NOTHING
                """, orderId, controlOperationId, sagaId, caseId, step) == 1;
    }

    public void advanceFence(UUID orderId, long newGeneration, UUID controlOperationId, UUID sagaId, UUID caseId,
                             String step) {
        jdbc.update("""
                UPDATE order_fence SET accepted_generation = ?, last_control_operation_id = ?, fence_saga_id = ?,
                       fence_case_id = ?, fence_step = ?, version = version + 1, updated_at = now()
                WHERE order_id = ?
                """, newGeneration, controlOperationId, sagaId, caseId, step, orderId);
    }

    // ---- reservation ------------------------------------------------------------------------

    public record Reservation(UUID id, UUID orderId, ReservationStatus status, long createdGeneration,
                              long acceptedGeneration, Instant leaseExpiresAt, String failureReason, long version) {
    }

    private static final String RESERVATION_COLUMNS = "id, order_id, status, created_generation, "
            + "accepted_generation, lease_expires_at, failure_reason, version";

    public Optional<Reservation> lockReservation(UUID orderId) {
        return jdbc.query("SELECT " + RESERVATION_COLUMNS + " FROM reservation WHERE order_id = ? FOR UPDATE",
                InventoryRepository::reservation, orderId).stream().findFirst();
    }

    public Optional<Reservation> findReservation(UUID orderId) {
        return jdbc.query("SELECT " + RESERVATION_COLUMNS + " FROM reservation WHERE order_id = ?",
                InventoryRepository::reservation, orderId).stream().findFirst();
    }

    /** RESERVED reservations whose lease has passed (database time), locked; others' locks are skipped. */
    public List<Reservation> lockDueForExpiry(int limit) {
        return jdbc.query("SELECT " + RESERVATION_COLUMNS + " FROM reservation WHERE status = 'RESERVED' "
                        + "AND lease_expires_at <= now() ORDER BY lease_expires_at LIMIT ? FOR UPDATE SKIP LOCKED",
                InventoryRepository::reservation, limit);
    }

    public void insertReservation(UUID id, UUID orderId, ReservationStatus status, long generation,
                                  Instant leaseExpiresAt, String failureReason) {
        jdbc.update("""
                INSERT INTO reservation (id, order_id, status, created_generation, accepted_generation,
                                         lease_expires_at, failure_reason)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, id, orderId, status.name(), generation, generation,
                leaseExpiresAt == null ? null : Timestamp.from(leaseExpiresAt), failureReason);
    }

    /** Applies a state-machine transition; returns the new version. */
    public long transition(Reservation reservation, ReservationStatus target) {
        return jdbc.queryForObject("""
                UPDATE reservation SET status = ?, version = version + 1, updated_at = now()
                WHERE id = ? AND status = ? RETURNING version
                """, Long.class, target.name(), reservation.id(), reservation.status().name());
    }

    public void setAcceptedGeneration(UUID orderId, long generation) {
        jdbc.update("UPDATE reservation SET accepted_generation = ?, version = version + 1, updated_at = now() "
                + "WHERE order_id = ?", generation, orderId);
    }

    public void insertLines(UUID reservationId, List<Line> lines, Map<String, LineFailure> failures) {
        for (Line line : lines) {
            LineFailure failure = failures.get(line.sku());
            jdbc.update("INSERT INTO reservation_line (reservation_id, sku, quantity, available, failure_reason) "
                            + "VALUES (?, ?, ?, ?, ?)", reservationId, line.sku(), line.quantity(),
                    failure == null ? null : failure.available(), failure == null ? null : failure.reason());
        }
    }

    /** Lines sorted by SKU (the lock order). */
    public List<Line> lines(UUID reservationId) {
        return jdbc.query("SELECT sku, quantity FROM reservation_line WHERE reservation_id = ? ORDER BY sku",
                (rs, n) -> new Line(rs.getString(1), rs.getInt(2)), reservationId);
    }

    public List<LineFailure> lineFailures(UUID reservationId) {
        return jdbc.query("SELECT sku, quantity, available, failure_reason FROM reservation_line "
                        + "WHERE reservation_id = ? AND failure_reason IS NOT NULL ORDER BY sku",
                (rs, n) -> new LineFailure(rs.getString(1), rs.getInt(2), rs.getInt(3), rs.getString(4)),
                reservationId);
    }

    // ---- stock ------------------------------------------------------------------------------

    /**
     * Locks the stock rows in SKU order. PostgreSQL locks rows as the sorted result is produced, so
     * concurrent transactions always acquire them in the same order (no deadlock).
     */
    public Map<String, StockLevel> lockStock(List<String> sortedSkus) {
        Map<String, StockLevel> levels = new LinkedHashMap<>();
        jdbc.query(connection -> {
            var statement = connection.prepareStatement(
                    "SELECT sku, on_hand, reserved FROM stock_item WHERE sku = ANY (?) ORDER BY sku FOR UPDATE");
            Array array = connection.createArrayOf("varchar", sortedSkus.toArray());
            statement.setArray(1, array);
            return statement;
        }, rs -> {
            levels.put(rs.getString(1), new StockLevel(rs.getString(1), rs.getInt(2), rs.getInt(3)));
        });
        return levels;
    }

    public Optional<StockLevel> lockStock(String sku) {
        return jdbc.query("SELECT sku, on_hand, reserved FROM stock_item WHERE sku = ? FOR UPDATE",
                (rs, n) -> new StockLevel(rs.getString(1), rs.getInt(2), rs.getInt(3)), sku).stream().findFirst();
    }

    /** Changes one stock row and records the movement. Constraints reject any oversell. */
    public void move(String sku, String kind, int onHandDelta, int reservedDelta, UUID orderId, UUID reservationId,
                     String reason) {
        int updated = jdbc.update("""
                UPDATE stock_item SET on_hand = on_hand + ?, reserved = reserved + ?, version = version + 1,
                       updated_at = now()
                WHERE sku = ?
                """, onHandDelta, reservedDelta, sku);
        if (updated != 1) {
            throw new IllegalStateException("Stock item " + sku + " vanished while locked");
        }
        jdbc.update("""
                INSERT INTO stock_movement (sku, kind, on_hand_delta, reserved_delta, order_id, reservation_id, reason)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, sku, kind, onHandDelta, reservedDelta, orderId, reservationId, reason);
    }

    public boolean createStockItem(String sku, UUID productId) {
        return jdbc.update("INSERT INTO stock_item (sku, product_id) VALUES (?, ?) ON CONFLICT (sku) DO NOTHING",
                sku, productId) == 1;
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
                InventoryRepository::receipt, orderId, generation, sagaId, step, operationKey, commandType)
                .stream().findFirst();
    }

    public List<Receipt> recentReceipts(UUID orderId, int limit) {
        return jdbc.query("SELECT " + RECEIPT_COLUMNS + " FROM participant_operation_receipt WHERE order_id = ? "
                + "ORDER BY completed_at DESC, id DESC LIMIT ?", InventoryRepository::receipt, orderId, limit);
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
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)""" + onConflict, r.id(), r.orderId(), r.sagaGeneration(), r.sagaId(), r.step(), r.operationKey(), r.commandType(),
                r.outcome(), r.reason(), r.resultingState(), r.participantVersion(), r.replyType(), r.replyPayload());
    }

    // ---- mapping ----------------------------------------------------------------------------

    private static Reservation reservation(ResultSet rs, int n) throws SQLException {
        Timestamp lease = rs.getTimestamp(6);
        return new Reservation(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                ReservationStatus.valueOf(rs.getString(3)), rs.getLong(4), rs.getLong(5),
                lease == null ? null : lease.toInstant(), rs.getString(7), rs.getLong(8));
    }

    private static Receipt receipt(ResultSet rs, int n) throws SQLException {
        return new Receipt(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getLong(3),
                rs.getObject(4, UUID.class), rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8),
                rs.getString(9), rs.getString(10), rs.getLong(11), rs.getString(12), rs.getString(13),
                rs.getTimestamp(14).toInstant());
    }
}
