package com.dcp.order.reconcile;

import com.dcp.order.domain.Invariants;
import com.dcp.order.domain.OrderStatus;
import com.dcp.order.domain.SagaStatus;
import com.dcp.order.reconcile.ParticipantClient.Observation;
import com.dcp.order.reconcile.ParticipantClient.ParticipantUnreachable;
import com.dcp.order.saga.SagaEngine;
import com.dcp.order.saga.SagaRepository;
import com.dcp.order.saga.SagaRepository.OrderRow;
import com.dcp.order.saga.SagaRepository.SagaRow;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The invariant sweep (PROJECT_SPEC.md §6.8.6): final orders without an active saga or unresolved
 * case are checked against I1–I4. Batches are claimed with {@code FOR UPDATE SKIP LOCKED}; the
 * participants are queried outside any transaction; each violation is handled in its own transaction
 * that re-checks everything under the order lock. {@code CANCELLED}/{@code REFUNDED} violations get
 * a repair saga (order unchanged); {@code CONFIRMED}/{@code REJECTED} violations open an
 * {@code INVARIANT_VIOLATION} case for an operator, because neither outcome can be inferred.
 */
@Component
public class InvariantSweep {

    private static final Logger log = LoggerFactory.getLogger(InvariantSweep.class);

    private final JdbcTemplate jdbc;
    private final SagaRepository sagas;
    private final SagaEngine engine;
    private final ParticipantClient participants;
    private final TransactionTemplate transactions;
    private final JsonMapper json;
    private final MeterRegistry meters;
    private final AtomicLong mismatches = new AtomicLong();

    public InvariantSweep(JdbcTemplate jdbc, SagaRepository sagas, SagaEngine engine, ParticipantClient participants,
                          TransactionTemplate transactions, JsonMapper json, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.sagas = sagas;
        this.engine = engine;
        this.participants = participants;
        this.transactions = transactions;
        this.json = json;
        this.meters = meters;
        Gauge.builder("payment_order_mismatches", mismatches, AtomicLong::get)
                .description("Final orders whose participants violated I1-I4 in the last sweep pass")
                .register(meters);
    }

    public enum Verdict { HOLDS, REPAIR_STARTED, CASE_OPENED, SKIPPED, UNREACHABLE }

    /** One pass over final orders not checked within {@code recheckAfter}. */
    public int runOnce(int batchSize, Duration recheckAfter) {
        List<UUID> batch = transactions.execute(s -> {
            List<UUID> ids = jdbc.queryForList("SELECT o.id FROM orders o WHERE o.status IN ('CONFIRMED', 'REJECTED', "
                    + "'CANCELLED', 'REFUNDED') AND (o.invariant_checked_at IS NULL OR o.invariant_checked_at < now() - "
                    + "?::interval) AND NOT EXISTS (SELECT 1 FROM saga_instance si WHERE si.order_id = o.id AND "
                    + "si.status NOT IN ('COMPLETED', 'HANDED_OFF', 'QUARANTINED')) AND NOT EXISTS (SELECT 1 FROM "
                    + "reconciliation_case rc WHERE rc.order_id = o.id AND rc.status <> 'RESOLVED') "
                    + "ORDER BY o.invariant_checked_at NULLS FIRST LIMIT ? FOR UPDATE OF o SKIP LOCKED", UUID.class,
                    recheckAfter.toMillis() + " milliseconds", batchSize);
            ids.forEach(id -> jdbc.update("UPDATE orders SET invariant_checked_at = now() WHERE id = ?", id));
            return ids;
        });
        long violations = 0;
        for (UUID orderId : batch) {
            Verdict verdict = check(orderId);
            if (verdict == Verdict.REPAIR_STARTED || verdict == Verdict.CASE_OPENED) {
                violations++;
            }
        }
        mismatches.set(violations);
        return batch.size();
    }

    /** Checks one order now (the sweep's per-order step). */
    public Verdict check(UUID orderId) {
        Observation observation;
        try {
            observation = participants.observe(orderId);
        } catch (ParticipantUnreachable e) {
            // Checked again on the next pass.
            jdbc.update("UPDATE orders SET invariant_checked_at = NULL WHERE id = ?", orderId);
            return Verdict.UNREACHABLE;
        }
        Verdict verdict = transactions.execute(s -> {
            Optional<OrderRow> order = sagas.lockOrder(orderId);
            if (order.isEmpty() || !(order.get().status().isTerminal() || order.get().status() == OrderStatus.CONFIRMED)
                    || sagas.unresolvedCase(orderId).isPresent()) {
                return Verdict.SKIPPED;
            }
            try {
                sagas.requireNoActiveSaga(orderId);
            } catch (IllegalStateException active) {
                return Verdict.SKIPPED;
            }
            Optional<String> violated = Invariants.violated(order.get().status(), observation.payment().status(),
                    observation.inventory().status());
            if (violated.isEmpty()) {
                return Verdict.HOLDS;
            }
            meters.counter("payment_order_mismatches_total", "invariant", violated.get()).increment();
            Optional<SagaRow> lastCompleted = sagas.sagasOf(orderId).stream()
                    .filter(saga -> saga.status() == SagaStatus.COMPLETED).reduce((first, second) -> second);
            OrderStatus status = order.get().status();
            if ((status == OrderStatus.CANCELLED || status == OrderStatus.REFUNDED) && lastCompleted.isPresent()) {
                engine.startRepair(order.get(), lastCompleted.get());
                log.warn("Order {} violates {}: repair saga started", orderId, violated.get());
                return Verdict.REPAIR_STARTED;
            }
            ObjectNode detail = json.createObjectNode();
            detail.put("invariant", violated.get());
            detail.set("inventory", observation.inventoryRaw());
            detail.set("payment", observation.paymentRaw());
            engine.insertCase(order.get(), lastCompleted.map(SagaRow::id).orElse(null), "INVARIANT_VIOLATION",
                    "AWAITING_OPERATOR", json.writeValueAsString(detail), null);
            log.warn("Order {} violates {}: case opened for an operator", orderId, violated.get());
            return Verdict.CASE_OPENED;
        });
        return verdict;
    }

    /** For tests and dashboards: the last pass's violation count. */
    public long lastPassMismatches() {
        return mismatches.get();
    }
}
