package com.dcp.order.saga;

import com.dcp.order.domain.OrderStatus;
import com.dcp.order.domain.SagaStatus;
import com.dcp.order.domain.SagaType;
import com.dcp.order.domain.Step;
import com.dcp.order.domain.StepStatus;
import com.dcp.order.domain.Trigger;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.IncorrectResultSizeDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/**
 * Plain JDBC access to the order and saga tables. Every method that changes order, saga, step or
 * case rows runs after the caller has locked the order row (§6.1 principle 3); deadlines are
 * computed in SQL from {@code now()} (§6.7.1).
 */
@Repository
public class SagaRepository {

    private final JdbcTemplate jdbc;

    public SagaRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ---- rows ---------------------------------------------------------------------------------

    public record OrderRow(UUID id, UUID customerId, OrderStatus status, BigDecimal totalAmount, String currency,
                           long sagaGeneration, Instant createdAt, Instant updatedAt, long version) {
    }

    public record LineRow(int lineNo, UUID productId, String sku, String name, BigDecimal unitPrice, int quantity) {
    }

    public record SagaRow(UUID id, UUID orderId, long generation, SagaType type, Trigger trigger, SagaStatus status,
                          Step.Stage currentStep, Instant leaseExpiresAt, String finalOutcome,
                          Instant windowDeadlineAt, UUID predecessorId, Instant startedAt, long version) {
    }

    public record StepRow(UUID sagaId, Step step, StepStatus status, int attempts, Integer maxAttempts,
                          Instant stepDeadlineAt, UUID lastCommandId, String operationKey, String outcome,
                          String replyPayload) {
    }

    public record DueStep(UUID orderId, UUID sagaId, Step step) {
    }

    public record CaseRow(UUID id, UUID orderId, UUID sagaId, String reason, String status) {
    }

    private static final RowMapper<OrderRow> ORDER = (rs, n) -> new OrderRow(rs.getObject("id", UUID.class),
            rs.getObject("customer_id", UUID.class), OrderStatus.valueOf(rs.getString("status")),
            rs.getBigDecimal("total_amount"), rs.getString("currency"), rs.getLong("saga_generation"),
            instant(rs, "created_at"), instant(rs, "updated_at"), rs.getLong("version"));

    private static final RowMapper<SagaRow> SAGA = (rs, n) -> new SagaRow(rs.getObject("id", UUID.class),
            rs.getObject("order_id", UUID.class), rs.getLong("saga_generation"),
            SagaType.valueOf(rs.getString("saga_type")), Trigger.valueOf(rs.getString("trigger")),
            SagaStatus.valueOf(rs.getString("status")), Step.Stage.valueOf(rs.getString("current_step")),
            instant(rs, "lease_expires_at"), rs.getString("final_outcome"), instant(rs, "window_deadline_at"),
            rs.getObject("predecessor_saga_id", UUID.class), instant(rs, "started_at"), rs.getLong("version"));

    private static final RowMapper<StepRow> STEP = (rs, n) -> new StepRow(rs.getObject("saga_id", UUID.class),
            Step.valueOf(rs.getString("step")), StepStatus.valueOf(rs.getString("status")), rs.getInt("attempts"),
            (Integer) rs.getObject("max_attempts"), instant(rs, "step_deadline_at"),
            rs.getObject("last_command_id", UUID.class), rs.getString("operation_key"), rs.getString("outcome"),
            rs.getString("reply_payload"));

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    public Instant now() {
        return jdbc.queryForObject("SELECT now()", Timestamp.class).toInstant();
    }

    // ---- orders -------------------------------------------------------------------------------

    public Optional<OrderRow> lockOrder(UUID orderId) {
        return jdbc.query("SELECT * FROM orders WHERE id = ? FOR UPDATE", ORDER, orderId).stream().findFirst();
    }

    public Optional<OrderRow> findOrder(UUID orderId) {
        return jdbc.query("SELECT * FROM orders WHERE id = ?", ORDER, orderId).stream().findFirst();
    }

    public List<OrderRow> ordersOf(UUID customerId, int page, int size) {
        return jdbc.query("SELECT * FROM orders WHERE customer_id = ? ORDER BY created_at DESC, id LIMIT ? OFFSET ?",
                ORDER, customerId, size, (long) page * size);
    }

    public long countOrdersOf(UUID customerId) {
        return jdbc.queryForObject("SELECT count(*) FROM orders WHERE customer_id = ?", Long.class, customerId);
    }

    public void insertOrder(UUID id, UUID customerId, BigDecimal total, String currency) {
        jdbc.update("INSERT INTO orders (id, customer_id, status, total_amount, currency, saga_generation) "
                + "VALUES (?, ?, 'PENDING', ?, ?, 1)", id, customerId, total, currency);
    }

    public void insertLine(UUID orderId, LineRow line) {
        jdbc.update("INSERT INTO order_line (order_id, line_no, product_id, sku, name_snapshot, unit_price_snapshot, "
                + "quantity) VALUES (?, ?, ?, ?, ?, ?, ?)", orderId, line.lineNo(), line.productId(), line.sku(),
                line.name(), line.unitPrice(), line.quantity());
    }

    public List<LineRow> lines(UUID orderId) {
        return jdbc.query("SELECT * FROM order_line WHERE order_id = ? ORDER BY line_no", (rs, n) -> new LineRow(
                rs.getInt("line_no"), rs.getObject("product_id", UUID.class), rs.getString("sku"),
                rs.getString("name_snapshot"), rs.getBigDecimal("unit_price_snapshot"), rs.getInt("quantity")),
                orderId);
    }

    /** A transition made by the owning saga; the expected status guards against a lost update. */
    public void setOrderStatus(UUID orderId, OrderStatus expected, OrderStatus target) {
        requireOne(jdbc.update("UPDATE orders SET status = ?, updated_at = now(), version = version + 1 "
                + "WHERE id = ? AND status = ?", target.name(), orderId, expected.name()), "order " + orderId);
    }

    /**
     * Increments the command epoch (and optionally the status) and records the increment (§6.2.3).
     *
     * @return the new generation
     */
    public long incrementGeneration(UUID orderId, OrderStatus expected, OrderStatus target, String reason,
                                    String actor, UUID caseId, UUID predecessorSagaId, UUID successorSagaId) {
        Long generation = jdbc.queryForObject("UPDATE orders SET status = ?, saga_generation = saga_generation + 1, "
                + "updated_at = now(), version = version + 1 WHERE id = ? AND status = ? RETURNING saga_generation",
                Long.class, target.name(), orderId, expected.name());
        insertGenerationEvent(orderId, generation - 1, generation, reason, actor, caseId, predecessorSagaId,
                successorSagaId);
        return generation;
    }

    public void insertGenerationEvent(UUID orderId, long previous, long next, String reason, String actor,
                                      UUID caseId, UUID predecessorSagaId, UUID successorSagaId) {
        jdbc.update("INSERT INTO order_generation_event (order_id, previous_generation, new_generation, reason, actor, "
                + "case_id, predecessor_saga_id, successor_saga_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?)", orderId,
                previous, next, reason, actor, caseId, predecessorSagaId, successorSagaId);
    }

    // ---- sagas --------------------------------------------------------------------------------

    public Optional<SagaRow> activeSaga(UUID orderId) {
        return jdbc.query("SELECT * FROM saga_instance WHERE order_id = ? AND status IN ('RUNNING', 'SUSPENDED')",
                SAGA, orderId).stream().findFirst();
    }

    public Optional<SagaRow> findSaga(UUID sagaId) {
        return jdbc.query("SELECT * FROM saga_instance WHERE id = ?", SAGA, sagaId).stream().findFirst();
    }

    public Optional<SagaRow> latestSaga(UUID orderId) {
        return jdbc.query("SELECT * FROM saga_instance WHERE order_id = ? ORDER BY saga_generation DESC LIMIT 1",
                SAGA, orderId).stream().findFirst();
    }

    /**
     * The initial placement: lease and pre-commit deadline measured from the order's database
     * {@code created_at} (§6.7 rule 1).
     */
    public void insertPlacement(UUID sagaId, UUID orderId, Duration preCommitDeadline, Duration leaseAfterCreation) {
        jdbc.update("INSERT INTO saga_instance (id, order_id, saga_generation, saga_type, trigger, target_outcome, "
                + "status, current_step, lease_expires_at, window_deadline_at) SELECT ?, id, 1, 'PLACEMENT', "
                + "'ORDER_PLACED', 'CONFIRMED', 'RUNNING', 'FENCE_PARTICIPANTS', created_at + ?::interval, "
                + "created_at + ?::interval FROM orders WHERE id = ?", sagaId, interval(leaseAfterCreation),
                interval(preCommitDeadline), orderId);
    }

    /** A successor saga at {@code FENCE_PARTICIPANTS}; its window is the compensation retry window. */
    public void insertSuccessor(UUID sagaId, UUID orderId, long generation, SagaType type, Trigger trigger,
                                UUID predecessorId, Duration window) {
        jdbc.update("INSERT INTO saga_instance (id, order_id, saga_generation, saga_type, trigger, target_outcome, "
                + "predecessor_saga_id, status, current_step, window_deadline_at) VALUES (?, ?, ?, ?, ?, ?, ?, "
                + "'RUNNING', 'FENCE_PARTICIPANTS', now() + ?::interval)", sagaId, orderId, generation, type.name(),
                trigger.name(), type.targetOutcome(), predecessorId, interval(window));
    }

    public void setStage(SagaRow saga, Step.Stage stage) {
        requireOne(jdbc.update("UPDATE saga_instance SET current_step = ?, version = version + 1 "
                + "WHERE id = ? AND version = ?", stage.name(), saga.id(), saga.version()), "saga " + saga.id());
    }

    /** Status change validated by the domain model, version-checked here. */
    public void setSagaStatus(SagaRow saga, SagaStatus target, String finalOutcome, Step.Stage stage) {
        saga.status().transitionTo(target, saga.type());
        boolean ends = target.isFinal();
        requireOne(jdbc.update("UPDATE saga_instance SET status = ?, final_outcome = ?, current_step = ?, "
                + "ended_at = CASE WHEN ? THEN now() ELSE ended_at END, version = version + 1 "
                + "WHERE id = ? AND version = ?", target.name(), finalOutcome, stage.name(), ends, saga.id(),
                saga.version()), "saga " + saga.id());
    }

    // ---- steps --------------------------------------------------------------------------------

    public List<StepRow> steps(UUID sagaId) {
        return jdbc.query("SELECT * FROM saga_step WHERE saga_id = ? ORDER BY step", STEP, sagaId);
    }

    public Optional<StepRow> step(UUID sagaId, Step step) {
        return jdbc.query("SELECT * FROM saga_step WHERE saga_id = ? AND step = ?", STEP, sagaId, step.name())
                .stream().findFirst();
    }

    public void insertStep(UUID sagaId, Step step, StepStatus status, Integer maxAttempts, String operationKey) {
        jdbc.update("INSERT INTO saga_step (saga_id, step, stage, status, max_attempts, operation_key) "
                + "VALUES (?, ?, ?, ?, ?, ?)", sagaId, step.name(), step.stage().name(), status.name(), maxAttempts,
                operationKey);
    }

    /** {@code PENDING → IN_FLIGHT} or a re-issue: one more attempt, a new database-time deadline. */
    public void markIssued(UUID sagaId, Step step, UUID commandId, Duration deadline) {
        requireOne(jdbc.update("UPDATE saga_step SET status = 'IN_FLIGHT', attempts = attempts + 1, "
                + "last_command_id = ?, step_deadline_at = now() + ?::interval WHERE saga_id = ? AND step = ? "
                + "AND status IN ('PENDING', 'IN_FLIGHT')", commandId, interval(deadline), sagaId, step.name()),
                "step " + sagaId + "/" + step);
    }

    public void completeStep(UUID sagaId, Step step, StepStatus status, String outcome, String replyPayload) {
        requireOne(jdbc.update("UPDATE saga_step SET status = ?, outcome = ?, reply_payload = ?::jsonb, "
                + "completed_at = now() WHERE saga_id = ? AND step = ? AND status = 'IN_FLIGHT'", status.name(),
                outcome, replyPayload, sagaId, step.name()), "step " + sagaId + "/" + step);
    }

    public void setOperationKey(UUID sagaId, Step step, String operationKey) {
        jdbc.update("UPDATE saga_step SET operation_key = ? WHERE saga_id = ? AND step = ?", operationKey, sagaId,
                step.name());
    }

    /**
     * A step outcome reconstructed by reconciliation from an exact receipt (§6.8.3.1) or proven by a
     * post-fence snapshot; records its source and the receipt identity.
     */
    public void completeStepReconciled(UUID sagaId, Step step, StepStatus status, String outcome, UUID receiptId,
                                       Long receiptVersion, String replyPayload) {
        requireOne(jdbc.update("UPDATE saga_step SET status = ?, outcome = ?, outcome_source = 'RECONCILIATION', "
                + "receipt_id = ?, receipt_version = ?, reply_payload = ?::jsonb, completed_at = now() "
                + "WHERE saga_id = ? AND step = ? AND status IN ('PENDING', 'IN_FLIGHT')", status.name(), outcome,
                receiptId, receiptVersion, replyPayload, sagaId, step.name()), "step " + sagaId + "/" + step);
    }

    /**
     * Closes an open step whose result no longer matters because the participant state already
     * decides the cell (§6.8.4). Never a success: recorded {@code FAILED} with {@code SUPERSEDED:cell}.
     */
    public int supersedeStep(UUID sagaId, Step step, String cell) {
        return jdbc.update("UPDATE saga_step SET status = 'FAILED', outcome = ?, outcome_source = 'RECONCILIATION', "
                + "completed_at = now() WHERE saga_id = ? AND step = ? AND status IN ('PENDING', 'IN_FLIGHT')",
                SUPERSEDED + cell, sagaId, step.name());
    }

    public static final String SUPERSEDED = "SUPERSEDED:";

    /** A step seeded from a post-fence snapshot (§6.8.8 step 5), e.g. a refund the participant reports failed. */
    public void insertObservedStep(UUID sagaId, Step step, StepStatus status, String operationKey, String outcome) {
        jdbc.update("INSERT INTO saga_step (saga_id, step, stage, status, operation_key, outcome, outcome_source, "
                + "completed_at) VALUES (?, ?, ?, ?, ?, ?, 'OBSERVED', now())", sagaId, step.name(),
                step.stage().name(), status.name(), operationKey, outcome);
    }

    /** RETRY_REFUND (§6.8.5): a failed refund step re-armed with a fresh refundAttemptId. */
    public void rearmRefund(UUID sagaId, String attemptId) {
        requireOne(jdbc.update("UPDATE saga_step SET status = 'PENDING', operation_key = ?, outcome = NULL, "
                + "reply_payload = NULL, completed_at = NULL, step_deadline_at = NULL, outcome_source = 'REPLY' "
                + "WHERE saga_id = ? AND step = 'REFUND_PAYMENT' AND status = 'FAILED'", attemptId, sagaId),
                "refund step " + sagaId);
    }

    /** Every saga of the order, oldest first. Throws when a row cannot be interpreted (F34). */
    public List<SagaRow> sagasOf(UUID orderId) {
        return jdbc.query("SELECT * FROM saga_instance WHERE order_id = ? ORDER BY saga_generation", SAGA, orderId);
    }

    /**
     * §6.8.8 rule 3, creation guard: read as text, every saga of the order must be final. A status
     * this version cannot interpret counts as active.
     */
    public void requireNoActiveSaga(UUID orderId) {
        List<String> statuses = jdbc.queryForList("SELECT status FROM saga_instance WHERE order_id = ?", String.class,
                orderId);
        if (!statuses.stream().allMatch(FINAL_RAW::contains)) {
            throw new IllegalStateException("Order " + orderId + " has an active or unreadable saga: " + statuses);
        }
    }

    private static final Set<String> FINAL_RAW = Set.of("COMPLETED", "HANDED_OFF", "QUARANTINED");

    /** The id of the order's non-final saga read without interpreting the row, if any (F34). */
    public Optional<UUID> rawNonFinalSaga(UUID orderId) {
        return jdbc.queryForList("SELECT id FROM saga_instance WHERE order_id = ? AND status NOT IN ('COMPLETED', "
                + "'HANDED_OFF', 'QUARANTINED') ORDER BY saga_generation DESC LIMIT 1", UUID.class, orderId).stream()
                .findFirst();
    }

    /** §6.8.8 rule 2: a status-only update that does not load the domain model. */
    public int suspendRaw(UUID sagaId) {
        return jdbc.update("UPDATE saga_instance SET status = 'SUSPENDED', version = version + 1 WHERE id = ? "
                + "AND status = 'RUNNING'", sagaId);
    }

    /** Steps any saga of this order has issued at least once (§6.8.4 C4). */
    public Set<Step> everIssued(UUID orderId) {
        return jdbc.queryForList("SELECT DISTINCT st.step FROM saga_step st JOIN saga_instance s ON s.id = st.saga_id "
                + "WHERE s.order_id = ? AND st.attempts > 0", String.class, orderId).stream().map(Step::valueOf)
                .collect(java.util.stream.Collectors.toCollection(() -> java.util.EnumSet.noneOf(Step.class)));
    }

    /** A resumed compensation gets a fresh retry window (§6.2.4 "re-armed with new deadlines"). */
    public void resetWindow(SagaRow saga, Duration window) {
        requireOne(jdbc.update("UPDATE saga_instance SET window_deadline_at = now() + ?::interval, version = version + 1 "
                + "WHERE id = ? AND version = ?", interval(window), saga.id(), saga.version()), "saga " + saga.id());
    }

    /** §6.8.8 step 2 and 3: snapshot the raw rows, then a version-checked status-only quarantine. */
    public void quarantine(UUID sagaId, UUID caseId, long snapshotVersion, String actor, String note) {
        int copied = jdbc.update("INSERT INTO saga_quarantine (saga_id, order_id, case_id, raw_saga, raw_steps, "
                + "snapshot_version, quarantined_by, note) SELECT s.id, s.order_id, ?, to_jsonb(s), COALESCE((SELECT "
                + "jsonb_agg(to_jsonb(st)) FROM saga_step st WHERE st.saga_id = s.id), '[]'::jsonb), s.version, ?, ? "
                + "FROM saga_instance s WHERE s.id = ? AND s.version = ?", caseId, actor, note, sagaId,
                snapshotVersion);
        requireOne(copied, "saga snapshot " + sagaId);
        requireOne(jdbc.update("UPDATE saga_instance SET status = 'QUARANTINED', ended_at = now(), version = version + 1 "
                + "WHERE id = ? AND version = ? AND status NOT IN ('COMPLETED', 'HANDED_OFF', 'QUARANTINED')", sagaId,
                snapshotVersion), "saga " + sagaId);
    }

    public Optional<Long> rawSagaVersion(UUID sagaId) {
        return jdbc.queryForList("SELECT version FROM saga_instance WHERE id = ?", Long.class, sagaId).stream()
                .findFirst();
    }

    public Optional<String> rawSagaStatus(UUID sagaId) {
        return jdbc.queryForList("SELECT status FROM saga_instance WHERE id = ?", String.class, sagaId).stream()
                .findFirst();
    }

    /** In-flight steps of running sagas whose deadline passed in database time. */
    public List<DueStep> dueSteps(int limit) {
        return jdbc.query("SELECT s.order_id, st.saga_id, st.step FROM saga_step st JOIN saga_instance s "
                + "ON s.id = st.saga_id WHERE st.status = 'IN_FLIGHT' AND st.step_deadline_at <= now() "
                + "AND s.status = 'RUNNING' ORDER BY st.step_deadline_at LIMIT ?", (rs, n) -> new DueStep(
                rs.getObject("order_id", UUID.class), rs.getObject("saga_id", UUID.class),
                Step.valueOf(rs.getString("step"))), limit);
    }

    /** Running placements past the pre-commit deadline that never issued {@code CommitInventory}. */
    public List<UUID> placementsPastPreCommitDeadline(int limit) {
        return jdbc.queryForList("SELECT order_id FROM saga_instance WHERE status = 'RUNNING' "
                + "AND saga_type = 'PLACEMENT' AND window_deadline_at <= now() AND current_step IN "
                + "('RESERVE_INVENTORY', 'AUTHORIZE_PAYMENT') ORDER BY window_deadline_at "
                + "LIMIT ?", UUID.class, limit);
    }

    /** Records a customer cancel for a placement that is still fencing; idempotent. */
    public void requestHandoff(UUID sagaId, Trigger trigger) {
        jdbc.update("INSERT INTO saga_handoff_request (saga_id, trigger) VALUES (?, ?) ON CONFLICT (saga_id) DO NOTHING",
                sagaId, trigger.name());
    }

    public Optional<Trigger> handoffRequest(UUID sagaId) {
        return jdbc.queryForList("SELECT trigger FROM saga_handoff_request WHERE saga_id = ?", String.class, sagaId)
                .stream().findFirst().map(Trigger::valueOf);
    }

    public boolean deadlinePassed(Instant deadline) {
        return deadline != null && Boolean.TRUE.equals(jdbc.queryForObject("SELECT ?::timestamptz <= now()",
                Boolean.class, Timestamp.from(deadline)));
    }

    // ---- reconciliation cases and observations ------------------------------------------------

    public Optional<CaseRow> unresolvedCase(UUID orderId) {
        return jdbc.query("SELECT id, order_id, saga_id, reason, status FROM reconciliation_case "
                + "WHERE order_id = ? AND status <> 'RESOLVED'", (rs, n) -> new CaseRow(rs.getObject("id", UUID.class),
                rs.getObject("order_id", UUID.class), rs.getObject("saga_id", UUID.class), rs.getString("reason"),
                rs.getString("status")), orderId).stream().findFirst();
    }

    public void insertCase(UUID caseId, UUID orderId, UUID sagaId, String reason, String status,
                           String observationJson) {
        jdbc.update("INSERT INTO reconciliation_case (id, order_id, saga_id, reason, status, next_attempt_at, "
                + "last_observation) VALUES (?, ?, ?, ?, ?, CASE WHEN ? = 'OPEN' THEN now() END, ?::jsonb)", caseId,
                orderId, sagaId, reason, status, status, observationJson);
    }

    public int resolveCaseBySaga(UUID sagaId, String resolution, String actor) {
        return jdbc.update("UPDATE reconciliation_case SET status = 'RESOLVED', resolution = ?, resolved_by = ?, "
                + "resolved_at = now(), version = version + 1 WHERE saga_id = ? AND status <> 'RESOLVED'",
                resolution, actor, sagaId);
    }

    /** A fence-only CLOSE whose fence was refused: the case needs an operator (F39). */
    public void markCaseConflict(UUID caseId) {
        jdbc.update("UPDATE reconciliation_case SET status = 'AWAITING_OPERATOR', reason = 'INTENT_CONFLICT', "
                + "claimed_by = NULL, claim_expires_at = NULL, version = version + 1 WHERE id = ? "
                + "AND status <> 'RESOLVED'", caseId);
    }

    /** F30 loop protection: cases opened for this order in the last 24 hours (database time). */
    public int casesOpenedWithin24h(UUID orderId) {
        return jdbc.queryForObject("SELECT count(*) FROM reconciliation_case WHERE order_id = ? "
                + "AND opened_at > now() - interval '24 hours'", Integer.class, orderId);
    }

    /** §5.2.2: a quarantined placement's order was closed by a fence-only {@code CLOSE} that proved I1. */
    public boolean orderClosedWithInvariantProven(UUID orderId) {
        return jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM reconciliation_case WHERE order_id = ? "
                + "AND status = 'RESOLVED' AND resolution = 'CLOSE')", Boolean.class, orderId);
    }

    public void insertCaseEvent(UUID eventId, UUID caseId, String event, String actor, String detailJson) {
        jdbc.update("INSERT INTO reconciliation_case_event (id, case_id, event, actor, detail) VALUES (?, ?, ?, ?, "
                + "?::jsonb)", eventId, caseId, event, actor, detailJson);
    }

    public void insertObservation(UUID id, UUID orderId, UUID messageId, String messageType, UUID sagaId,
                                  Long generation, String step, String disposition, String payloadJson) {
        jdbc.update("INSERT INTO participant_observation (id, order_id, message_id, message_type, saga_id, "
                + "saga_generation, step, disposition, payload) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)", id,
                orderId, messageId, messageType, sagaId, generation, step, disposition, payloadJson);
    }

    // ---- helpers ------------------------------------------------------------------------------

    static String interval(Duration duration) {
        return duration.toMillis() + " milliseconds";
    }

    private static void requireOne(int updated, String what) {
        if (updated != 1) {
            throw new IncorrectResultSizeDataAccessException("Concurrent change to " + what, 1, updated);
        }
    }
}
