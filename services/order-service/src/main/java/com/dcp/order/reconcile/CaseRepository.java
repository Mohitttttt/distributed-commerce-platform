package com.dcp.order.reconcile;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/**
 * Reconciliation-case rows (PROJECT_SPEC.md §6.2.3, §6.8). The claim is a conditional update
 * (§6.8.2 step 1); every later change is checked against the version the claim returned, so a run
 * whose claim was taken over changes nothing (F25, F26).
 */
@Repository
public class CaseRepository {

    private final JdbcTemplate jdbc;

    public CaseRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record CaseRecord(UUID id, UUID orderId, UUID sagaId, String reason, String status, int autoAttempts,
                             String claimedBy, UUID controlOperationId, Long fenceGeneration,
                             String fenceInventoryStatus, String fencePaymentStatus, Instant fenceDeadlineAt,
                             Integer fenceAttempts, String lastObservation, String resolution, Instant openedAt,
                             long version) {

        public boolean closing() {
            return controlOperationId != null;
        }

        public boolean bothFenced() {
            return "ACKNOWLEDGED".equals(fenceInventoryStatus) && "ACKNOWLEDGED".equals(fencePaymentStatus);
        }
    }

    private static final RowMapper<CaseRecord> CASE = (rs, n) -> new CaseRecord(rs.getObject("id", UUID.class),
            rs.getObject("order_id", UUID.class), rs.getObject("saga_id", UUID.class), rs.getString("reason"),
            rs.getString("status"), rs.getInt("auto_attempts"), rs.getString("claimed_by"),
            rs.getObject("control_operation_id", UUID.class), (Long) rs.getObject("fence_generation"),
            rs.getString("fence_inventory_status"), rs.getString("fence_payment_status"),
            instant(rs, "fence_deadline_at"), (Integer) rs.getObject("fence_attempts"),
            rs.getString("last_observation"), rs.getString("resolution"), instant(rs, "opened_at"),
            rs.getLong("version"));

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    public Optional<CaseRecord> find(UUID caseId) {
        return jdbc.query("SELECT * FROM reconciliation_case WHERE id = ?", CASE, caseId).stream().findFirst();
    }

    /** Row lock, taken after the order row (lock order: order → saga → step → case, §6.8.7). */
    public Optional<CaseRecord> lock(UUID caseId) {
        return jdbc.query("SELECT * FROM reconciliation_case WHERE id = ? FOR UPDATE", CASE, caseId).stream()
                .findFirst();
    }

    public List<CaseRecord> list(String status, Boolean requiresOperator, int limit) {
        StringBuilder sql = new StringBuilder("SELECT * FROM reconciliation_case WHERE 1 = 1");
        List<Object> args = new java.util.ArrayList<>();
        if (status != null) {
            sql.append(" AND status = ?");
            args.add(status);
        }
        if (requiresOperator != null) {
            sql.append(requiresOperator ? " AND status = 'AWAITING_OPERATOR'" : " AND status <> 'AWAITING_OPERATOR'");
        }
        sql.append(" ORDER BY opened_at DESC LIMIT ?");
        args.add(limit);
        return jdbc.query(sql.toString(), CASE, args.toArray());
    }

    /** Cases the job may claim now: due {@code OPEN} cases and {@code CLAIMED} cases whose lease expired. */
    public List<UUID> due(int limit) {
        return jdbc.queryForList("SELECT id FROM reconciliation_case WHERE (status = 'OPEN' AND next_attempt_at <= now()) "
                + "OR (status = 'CLAIMED' AND claim_expires_at < now()) ORDER BY opened_at LIMIT ?", UUID.class, limit);
    }

    /**
     * §6.8.2 step 1. Automatic runs never claim {@code AWAITING_OPERATOR} cases; operator actions may.
     *
     * @return the case version this claim holds, or empty when someone else owns the case
     */
    public Optional<Long> claim(UUID caseId, String claimant, Duration ttl, boolean operator) {
        String operatorClause = operator ? " OR status IN ('AWAITING_OPERATOR', 'OPEN')" : "";
        return jdbc.queryForList("UPDATE reconciliation_case SET status = 'CLAIMED', claimed_by = ?, "
                + "claim_expires_at = now() + ?::interval, version = version + 1 WHERE id = ? AND ((status = 'OPEN' "
                + "AND next_attempt_at <= now()) OR (status = 'CLAIMED' AND claim_expires_at < now())" + operatorClause
                + ") RETURNING version", Long.class, claimant, ttl.toMillis() + " milliseconds", caseId).stream()
                .findFirst();
    }

    /** The claim is still ours: status {@code CLAIMED} at the claimed version. */
    public boolean holds(CaseRecord row, long claimedVersion) {
        return "CLAIMED".equals(row.status()) && row.version() == claimedVersion;
    }

    /** {@code CLAIMED → OPEN} after a failed attempt, with doubled backoff (§6.2.4). */
    public void reopen(UUID caseId, long version, Duration backoff, String observationJson) {
        jdbc.update("UPDATE reconciliation_case SET status = 'OPEN', auto_attempts = auto_attempts + 1, "
                + "next_attempt_at = now() + ?::interval, claimed_by = NULL, claim_expires_at = NULL, "
                + "last_observation = COALESCE(?::jsonb, last_observation), version = version + 1 "
                + "WHERE id = ? AND version = ?", backoff.toMillis() + " milliseconds", observationJson, caseId, version);
    }

    /** {@code CLAIMED → AWAITING_OPERATOR} with the reason that needs a human. */
    public void awaitOperator(UUID caseId, long version, String reason, String observationJson) {
        jdbc.update("UPDATE reconciliation_case SET status = 'AWAITING_OPERATOR', reason = ?, claimed_by = NULL, "
                + "claim_expires_at = NULL, last_observation = COALESCE(?::jsonb, last_observation), "
                + "version = version + 1 WHERE id = ? AND version = ?", reason, observationJson, caseId, version);
    }

    /** {@code CLAIMED → RESOLVED}; final. */
    public void resolve(UUID caseId, long version, String resolution, String actor, String note,
                        String observationJson) {
        int updated = jdbc.update("UPDATE reconciliation_case SET status = 'RESOLVED', resolution = ?, resolved_by = ?, "
                + "resolution_note = ?, resolved_at = now(), claimed_by = NULL, claim_expires_at = NULL, "
                + "last_observation = COALESCE(?::jsonb, last_observation), version = version + 1 "
                + "WHERE id = ? AND version = ? AND status <> 'RESOLVED'", resolution, actor, note, observationJson,
                caseId, version);
        if (updated != 1) {
            throw new org.springframework.dao.IncorrectResultSizeDataAccessException("case " + caseId, 1, updated);
        }
    }

    public void resetAttempts(UUID caseId) {
        jdbc.update("UPDATE reconciliation_case SET auto_attempts = 0, version = version + 1 WHERE id = ? "
                + "AND status <> 'RESOLVED'", caseId);
    }

    // ---- fence-only CLOSE (§6.2.6) ----------------------------------------------------------

    public void startCloseFence(UUID caseId, long version, long generation, Duration deadline) {
        int updated = jdbc.update("UPDATE reconciliation_case SET control_operation_id = id, fence_generation = ?, "
                + "fence_inventory_status = 'PENDING', fence_payment_status = 'PENDING', "
                + "fence_deadline_at = now() + ?::interval, fence_attempts = 1, status = 'AWAITING_OPERATOR', "
                + "claimed_by = NULL, claim_expires_at = NULL, version = version + 1 WHERE id = ? AND version = ?",
                generation, deadline.toMillis() + " milliseconds", caseId, version);
        if (updated != 1) {
            throw new org.springframework.dao.IncorrectResultSizeDataAccessException("case " + caseId, 1, updated);
        }
    }

    /** Records one participant's fence result; returns the updated row. */
    public CaseRecord markFence(UUID caseId, String participant, String status) {
        String column = "INVENTORY".equals(participant) ? "fence_inventory_status" : "fence_payment_status";
        jdbc.update("UPDATE reconciliation_case SET " + column + " = ?, version = version + 1 WHERE id = ? AND "
                + column + " <> 'ACKNOWLEDGED'", status, caseId);
        return find(caseId).orElseThrow();
    }

    /** Both acknowledgements are durable: the case becomes due so a run verifies the invariants. */
    public void closeFenced(UUID caseId) {
        jdbc.update("UPDATE reconciliation_case SET status = 'OPEN', next_attempt_at = now(), fence_deadline_at = NULL, "
                + "version = version + 1 WHERE id = ? AND status = 'AWAITING_OPERATOR'", caseId);
    }

    /** Cases whose CLOSE fences are still unacknowledged past their deadline (F38). */
    public List<UUID> closeFencesDue(int limit) {
        return jdbc.queryForList("SELECT id FROM reconciliation_case WHERE status <> 'RESOLVED' "
                + "AND control_operation_id IS NOT NULL AND fence_deadline_at <= now() AND (fence_inventory_status = "
                + "'PENDING' OR fence_payment_status = 'PENDING') ORDER BY fence_deadline_at LIMIT ?", UUID.class, limit);
    }

    public void touchCloseFence(UUID caseId, Duration deadline) {
        jdbc.update("UPDATE reconciliation_case SET fence_deadline_at = now() + ?::interval, "
                + "fence_attempts = fence_attempts + 1 WHERE id = ?", deadline.toMillis() + " milliseconds", caseId);
    }

    // ---- operator actions (§6.8.5) ----------------------------------------------------------

    public record StoredAction(UUID caseId, String action, int responseCode, String responseBody) {
    }

    public Optional<StoredAction> storedAction(UUID actorId, UUID key) {
        return jdbc.query("SELECT case_id, action, response_code, response_body FROM operator_action "
                + "WHERE actor_id = ? AND idempotency_key = ?", (rs, n) -> new StoredAction(
                rs.getObject("case_id", UUID.class), rs.getString("action"), rs.getInt("response_code"),
                rs.getString("response_body")), actorId, key).stream().findFirst();
    }

    /**
     * Stores an operator action's response; {@code false} if a concurrent request already stored one
     * for the same (actor, key), in which case the caller must roll its transaction back.
     */
    public boolean storeAction(UUID actorId, UUID key, UUID caseId, String action, String note, int code,
                               String body) {
        return jdbc.update("INSERT INTO operator_action (actor_id, idempotency_key, case_id, action, note, "
                + "response_code, response_body) VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING", actorId, key,
                caseId, action, note, code, body) == 1;
    }
}
