package com.dcp.order;

import static org.assertj.core.api.Assertions.assertThat;

import com.dcp.order.Api.Response;
import com.dcp.order.reconcile.CaseFenceHandler;
import com.dcp.order.reconcile.CaseRepository;
import com.dcp.order.reconcile.InvariantSweep;
import com.dcp.order.reconcile.ReconciliationScheduler;
import com.dcp.order.reconcile.ReconciliationService;
import com.dcp.order.reconcile.ReconciliationService.Result;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Reconciliation end to end (PROJECT_SPEC.md §6.8; F9, F11, F15, F23–F30, F32, F38, F39; R5, R11,
 * R12): real saga states, participant status queries answered by {@link ParticipantStub}, and the
 * claim → validate → observe → apply run invoked directly (the job's thread is off).
 */
class ReconciliationIT extends AbstractOrderIT {

    @Autowired
    ReconciliationService reconciliation;

    @Autowired
    ReconciliationScheduler reconciliationJob;

    @Autowired
    CaseRepository caseRepository;

    @Autowired
    InvariantSweep sweep;

    @Autowired
    CaseFenceHandler caseFences;

    @Autowired
    MeterRegistry meterRegistry;

    Api api;

    /** The registered {@code payment_order_mismatches} gauge, as Prometheus scrapes it. */
    double mismatchGauge() {
        return meterRegistry.get("payment_order_mismatches").gauge().value();
    }

    @BeforeEach
    void api() {
        api = new Api("http://localhost:" + port);
    }

    // ---- fixtures ---------------------------------------------------------------------------

    UUID activeSaga(UUID orderId) {
        return jdbc.queryForObject("SELECT id FROM saga_instance WHERE order_id = ? ORDER BY saga_generation DESC "
                + "LIMIT 1", UUID.class, orderId);
    }

    String operationKey(UUID orderId, String step) {
        return jdbc.queryForObject("SELECT st.operation_key FROM saga_step st JOIN saga_instance s ON s.id = st.saga_id "
                + "WHERE s.order_id = ? AND st.step = ? ORDER BY s.saga_generation DESC LIMIT 1", String.class, orderId,
                step);
    }

    /** The step's attempts are used up and its deadline passed: the scheduler opens the case (F9, F11). */
    UUID exhaust(UUID orderId, String step) {
        jdbc.update("UPDATE saga_step st SET attempts = max_attempts, step_deadline_at = now() - interval '1 second' "
                + "FROM saga_instance s WHERE s.id = st.saga_id AND s.order_id = ? AND st.step = ?", orderId, step);
        scheduler.runOnce();
        assertThat(cases(orderId)).containsExactly("OUTCOME_UNRESOLVED:OPEN");
        return openCase(orderId);
    }

    UUID openCase(UUID orderId) {
        return jdbc.queryForObject("SELECT id FROM reconciliation_case WHERE order_id = ? AND status <> 'RESOLVED'",
                UUID.class, orderId);
    }

    BigDecimal total(UUID orderId) {
        return jdbc.queryForObject("SELECT total_amount FROM orders WHERE id = ?", BigDecimal.class, orderId);
    }

    ArrayNode orderLines(UUID orderId) {
        ArrayNode lines = json.createArrayNode();
        jdbc.query("SELECT sku, quantity FROM order_line WHERE order_id = ? ORDER BY line_no", rs -> {
            lines.addObject().put("sku", rs.getString(1)).put("quantity", rs.getInt(2));
        }, orderId);
        return lines;
    }

    ObjectNode receipt(UUID orderId, String step, String commandType, String outcome, String resultingState) {
        ObjectNode r = json.createObjectNode();
        r.put("receiptId", UUID.randomUUID().toString());
        r.put("sagaGeneration", generation(orderId));
        r.put("sagaId", activeSaga(orderId).toString());
        r.put("step", step);
        r.put("operationKey", operationKey(orderId, step));
        r.put("commandType", commandType);
        r.put("outcome", outcome);
        r.put("resultingState", resultingState);
        r.put("participantVersion", 9);
        return r;
    }

    /** What Inventory's status query returns (§6.6.3). */
    void inventory(UUID orderId, long generation, String status, ObjectNode... receipts) {
        ObjectNode snapshot = json.createObjectNode();
        snapshot.put("orderId", orderId.toString());
        snapshot.put("acceptedGeneration", generation);
        if (status != null) {
            ObjectNode reservation = snapshot.putObject("reservation");
            reservation.put("status", status);
            reservation.put("version", 3);
            reservation.set("lines", orderLines(orderId));
        }
        ArrayNode list = snapshot.putArray("receipts");
        for (ObjectNode r : receipts) {
            list.add(r);
        }
        participants.inventory(orderId, json.writeValueAsString(snapshot));
    }

    /** What Payment's status query returns (§6.6.4). */
    void payment(UUID orderId, long generation, String status, BigDecimal amount, ObjectNode... receipts) {
        ObjectNode snapshot = json.createObjectNode();
        snapshot.put("orderId", orderId.toString());
        snapshot.put("acceptedGeneration", generation);
        if (status != null) {
            ObjectNode payment = snapshot.putObject("payment");
            payment.put("status", status);
            payment.put("version", 4);
            payment.put("amount", amount);
            payment.put("currency", "USD");
        }
        ArrayNode list = snapshot.putArray("receipts");
        for (ObjectNode r : receipts) {
            list.add(r);
        }
        participants.payment(orderId, json.writeValueAsString(snapshot));
    }

    Result run(UUID caseId) {
        return reconciliation.run(caseId, ReconciliationService.JOB, false);
    }

    String caseRow(UUID caseId) {
        return jdbc.queryForObject("SELECT reason || ':' || status || ':' || COALESCE(resolution, '-') "
                + "FROM reconciliation_case WHERE id = ?", String.class, caseId);
    }

    String stepSource(UUID orderId, String step) {
        return jdbc.queryForObject("SELECT st.status || ':' || st.outcome_source FROM saga_step st JOIN saga_instance s "
                + "ON s.id = st.saga_id WHERE s.order_id = ? AND st.step = ? ORDER BY s.saga_generation DESC LIMIT 1",
                String.class, orderId, step);
    }

    long count(List<String> commands, String type) {
        return commands.stream().filter(c -> c.startsWith(type + "@")).count();
    }

    Response action(UUID caseId, String token, String key, String action, String note) {
        ObjectNode body = json.createObjectNode();
        body.put("action", action);
        if (note != null) {
            body.put("note", note);
        }
        return api.post("/api/v1/admin/reconciliation-cases/" + caseId + "/actions", token,
                json.writeValueAsString(body), "Idempotency-Key", key);
    }

    UUID confirmed() {
        UUID orderId = place();
        Participants p = new Participants(orderId).fenced().reserved().authorized().committed();
        p.captured();
        assertThat(orderStatus(orderId)).isEqualTo("CONFIRMED");
        return orderId;
    }

    // ---- lost replies reconstructed from exact receipts (§6.8.3.1) ---------------------------

    @Nested
    class LostOutcomes {

        @Test
        void f9ALostCommitReplyIsProvenByItsReceiptAndThePlacementResumesAtCapture() {
            UUID orderId = place();
            Participants p = new Participants(orderId).fenced().reserved().authorized();
            UUID caseId = exhaust(orderId, "COMMIT_INVENTORY");
            assertThat(sagas(orderId)).containsExactly("PLACEMENT:SUSPENDED:1");

            inventory(orderId, 1, "COMMITTED", receipt(orderId, "COMMIT_INVENTORY", "CommitInventory",
                    "InventoryCommitted", "COMMITTED"));
            payment(orderId, 1, "AUTHORIZED", total(orderId));
            Result result = run(caseId);

            assertThat(result.outcome()).isEqualTo("RESOLVED_RESUME");
            assertThat(result.cell()).isEqualTo("L17");
            assertThat(caseRow(caseId)).isEqualTo("OUTCOME_UNRESOLVED:RESOLVED:RESUME");
            assertThat(stepSource(orderId, "COMMIT_INVENTORY")).isEqualTo("SUCCEEDED:RECONCILIATION");
            assertThat(orderStatus(orderId)).isEqualTo("INVENTORY_COMMITTED");
            assertThat(sagas(orderId)).containsExactly("PLACEMENT:RUNNING:1");
            assertThat(commands(orderId)).last().isEqualTo("CapturePayment@1");

            p.captured();
            assertThat(orderStatus(orderId)).isEqualTo("CONFIRMED");
            assertThat(events(orderId)).containsExactly("OrderReconciliationRequired", "OrderConfirmed");
        }

        @Test
        void f11ALostCaptureReplyCompletesThroughL20Only() {
            UUID orderId = place();
            new Participants(orderId).fenced().reserved().authorized().committed();
            UUID caseId = exhaust(orderId, "CAPTURE_PAYMENT");

            inventory(orderId, 1, "COMMITTED");
            payment(orderId, 1, "CAPTURED", total(orderId), receipt(orderId, "CAPTURE_PAYMENT", "CapturePayment",
                    "PaymentCaptured", "CAPTURED"));
            Result result = run(caseId);

            assertThat(result.cell()).isEqualTo("L20");
            assertThat(orderStatus(orderId)).isEqualTo("CONFIRMED");
            assertThat(sagas(orderId)).containsExactly("PLACEMENT:COMPLETED:1");
            assertThat(caseRow(caseId)).isEqualTo("OUTCOME_UNRESOLVED:RESOLVED:COMPLETE");
            assertThat(stepSource(orderId, "CAPTURE_PAYMENT")).isEqualTo("SUCCEEDED:RECONCILIATION");
            assertThat(events(orderId)).containsExactly("OrderReconciliationRequired", "OrderConfirmed");
        }

        @Test
        void l21ACaptureThatDoesNotMatchTheOrderIsAConflict() {
            UUID orderId = place();
            new Participants(orderId).fenced().reserved().authorized().committed();
            UUID caseId = exhaust(orderId, "CAPTURE_PAYMENT");
            List<String> before = commands(orderId);

            inventory(orderId, 1, "COMMITTED");
            payment(orderId, 1, "CAPTURED", total(orderId).add(BigDecimal.ONE), receipt(orderId, "CAPTURE_PAYMENT",
                    "CapturePayment", "PaymentCaptured", "CAPTURED"));
            Result result = run(caseId);

            assertThat(result.cell()).isEqualTo("L21");
            assertThat(caseRow(caseId)).isEqualTo("INTENT_CONFLICT:AWAITING_OPERATOR:-");
            assertThat(orderStatus(orderId)).isEqualTo("INVENTORY_COMMITTED");
            assertThat(sagas(orderId)).containsExactly("PLACEMENT:SUSPENDED:1");
            assertThat(commands(orderId)).isEqualTo(before);
            assertThat(events(orderId)).as("only the case opening, no outcome").containsExactly(
                    "OrderReconciliationRequired");
        }

        @Test
        void l14WithoutAReceiptAPossiblyPendingCommitIsReissuedNeverCompensated() {
            UUID orderId = place();
            new Participants(orderId).fenced().reserved().authorized();
            String key = operationKey(orderId, "COMMIT_INVENTORY");
            UUID caseId = exhaust(orderId, "COMMIT_INVENTORY");
            long before = count(commands(orderId), "CommitInventory");

            inventory(orderId, 1, "RESERVED");
            payment(orderId, 1, "AUTHORIZED", total(orderId));
            Result result = run(caseId);

            assertThat(result.cell()).isEqualTo("L14");
            assertThat(count(commands(orderId), "CommitInventory")).isEqualTo(before + 1);
            assertThat(operationKey(orderId, "COMMIT_INVENTORY")).as("same business operation").isEqualTo(key);
            assertThat(commands(orderId)).noneMatch(c -> c.startsWith("VoidPayment") || c.startsWith("Release"));
            assertThat(orderStatus(orderId)).isEqualTo("PAYMENT_AUTHORIZED");
        }

        @Test
        void aReceiptForAnotherOperationProvesNothing() {
            UUID orderId = place();
            new Participants(orderId).fenced().reserved().authorized();
            UUID caseId = exhaust(orderId, "COMMIT_INVENTORY");

            ObjectNode foreign = receipt(orderId, "COMMIT_INVENTORY", "CommitInventory", "InventoryCommitted",
                    "COMMITTED");
            foreign.put("operationKey", "some-other-operation");
            inventory(orderId, 1, "COMMITTED", foreign);
            payment(orderId, 1, "AUTHORIZED", total(orderId));
            Result result = run(caseId);

            assertThat(result.cell()).as("commit not proven").isEqualTo("L17:unproven-commit");
            assertThat(caseRow(caseId)).isEqualTo("INTENT_CONFLICT:AWAITING_OPERATOR:-");
            assertThat(stepSource(orderId, "COMMIT_INVENTORY")).isEqualTo("IN_FLIGHT:REPLY");
        }
    }

    // ---- pre-checks, budget and claims ------------------------------------------------------

    @Nested
    class PreChecksAndClaims {

        @Test
        void c0AParticipantAtAnotherGenerationIsAConflictAndNothingIsIssued() {
            UUID orderId = place();
            new Participants(orderId).fenced().reserved().authorized();
            UUID caseId = exhaust(orderId, "COMMIT_INVENTORY");
            List<String> before = commands(orderId);

            inventory(orderId, 1, "RESERVED");
            payment(orderId, 3, "AUTHORIZED", total(orderId));
            Result result = run(caseId);

            assertThat(result.cell()).isEqualTo("C0");
            assertThat(caseRow(caseId)).isEqualTo("INTENT_CONFLICT:AWAITING_OPERATOR:-");
            assertThat(commands(orderId)).isEqualTo(before);
        }

        @Test
        void c3ASucceededStepTheParticipantDoesNotShowIsAConflict() {
            UUID orderId = place();
            new Participants(orderId).fenced().reserved().authorized();
            UUID caseId = exhaust(orderId, "COMMIT_INVENTORY");

            inventory(orderId, 1, "FAILED");
            payment(orderId, 1, "AUTHORIZED", total(orderId));

            assertThat(run(caseId).cell()).isEqualTo("C3:RESERVE_INVENTORY");
            assertThat(caseRow(caseId)).isEqualTo("INTENT_CONFLICT:AWAITING_OPERATOR:-");
        }

        @Test
        void c2UnreachableParticipantsBackOffAndF30ExhaustsTheBudget() {
            UUID orderId = place();
            new Participants(orderId).fenced().reserved().authorized();
            UUID caseId = exhaust(orderId, "COMMIT_INVENTORY");
            participants.forget(orderId);

            assertThat(run(caseId).cell()).isEqualTo("C2");
            assertThat(caseRow(caseId)).isEqualTo("OUTCOME_UNRESOLVED:OPEN:-");
            assertThat(jdbc.queryForObject("SELECT auto_attempts FROM reconciliation_case WHERE id = ?", Integer.class,
                    caseId)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT next_attempt_at > now() + interval '50 seconds' FROM "
                    + "reconciliation_case WHERE id = ?", Boolean.class, caseId)).as("1m backoff").isTrue();
            assertThat(run(caseId).outcome()).as("not due yet").isEqualTo("NOT_CLAIMED");

            jdbc.update("UPDATE reconciliation_case SET auto_attempts = 4, next_attempt_at = now() WHERE id = ?", caseId);
            reconciliationJob.runOnce();
            assertThat(caseRow(caseId)).isEqualTo("AUTO_RESOLUTION_EXHAUSTED:AWAITING_OPERATOR:-");
            assertThat(run(caseId).outcome()).as("the job never claims operator cases").isEqualTo("NOT_CLAIMED");
        }

        @Test
        void f26AClaimedCaseIsNotRunTwice() {
            UUID orderId = place();
            new Participants(orderId).fenced().reserved().authorized();
            UUID caseId = exhaust(orderId, "COMMIT_INVENTORY");
            inventory(orderId, 1, "RESERVED");
            payment(orderId, 1, "AUTHORIZED", total(orderId));

            Optional<Long> competing = transactions.execute(s -> caseRepository.claim(caseId, "other-instance",
                    Duration.ofMinutes(2), false));
            assertThat(competing).isPresent();
            long before = count(commands(orderId), "CommitInventory");

            assertThat(run(caseId).outcome()).isEqualTo("NOT_CLAIMED");
            assertThat(count(commands(orderId), "CommitInventory")).isEqualTo(before);

            // F25: the other claim expires; the next run takes over and decides once.
            jdbc.update("UPDATE reconciliation_case SET claim_expires_at = now() - interval '1 second' WHERE id = ?",
                    caseId);
            assertThat(run(caseId).cell()).isEqualTo("L14");
            assertThat(run(caseId).outcome()).isEqualTo("NOT_CLAIMED");
            assertThat(count(commands(orderId), "CommitInventory")).isEqualTo(before + 1);
        }
    }

    // ---- operator actions (§6.8.5) ----------------------------------------------------------

    @Nested
    class OperatorActions {

        UUID refundFailed() {
            UUID orderId = place();
            Participants p = new Participants(orderId).fenced().reserved().authorized().committed();
            p.captureFailed();
            p.fenced("COMMITTED", "CAPTURED");
            p.refundFailed();
            p.restocked();
            assertThat(cases(orderId)).containsExactly("REFUND_FAILED:AWAITING_OPERATOR");
            return orderId;
        }

        @Test
        void f15RetryRefundUsesANewAttemptAndIsIdempotentPerKey() {
            UUID orderId = refundFailed();
            UUID caseId = openCase(orderId);
            String previous = new Participants(orderId).command("RefundPayment").path("refundAttemptId").asString();
            inventory(orderId, 2, "RESTOCKED");
            payment(orderId, 2, "REFUND_FAILED", total(orderId));
            String admin = TOKENS.admin(UUID.randomUUID().toString());
            String key = UUID.randomUUID().toString();

            // The longest accepted note (1000 characters) is stored with the action's effects (§6.8.5).
            String note = "Card issuer confirmed the account. " + "n".repeat(1000 - 35);
            Response first = action(caseId, admin, key, "RETRY_REFUND", note).assertStatus(200);
            assertThat(first.json().path("outcome").asString()).isEqualTo("RESOLVED_RESUME");
            assertThat(jdbc.queryForObject("SELECT note FROM operator_action WHERE case_id = ?", String.class, caseId))
                    .hasSize(1000);
            String attempt = new Participants(orderId).command("RefundPayment").path("refundAttemptId").asString();
            assertThat(attempt).isNotEqualTo(previous);

            Response replay = action(caseId, admin, key, "RETRY_REFUND", note).assertStatus(200);
            assertThat(replay.header("Idempotent-Replayed")).isEqualTo("true");
            assertThat(replay.body()).isEqualTo(first.body());
            assertThat(count(commands(orderId), "RefundPayment")).isEqualTo(2);

            new Participants(orderId).refunded();
            assertThat(orderStatus(orderId)).isEqualTo("CANCELLED");
            assertThat(sagas(orderId)).last().isEqualTo("CANCELLATION:COMPLETED:2:CAPTURE_FAILED");
        }

        @Test
        void actionsNeedAnAdminANoteAndAKnownAction() {
            UUID orderId = refundFailed();
            UUID caseId = openCase(orderId);
            String admin = TOKENS.admin(UUID.randomUUID().toString());

            action(caseId, TOKENS.customer(UUID.randomUUID().toString()), UUID.randomUUID().toString(), "RETRY",
                    "x").assertStatus(403);
            action(caseId, admin, UUID.randomUUID().toString(), "RETRY_REFUND", " ").assertStatus(400);
            action(caseId, admin, UUID.randomUUID().toString(), "FORCE_CONFIRM", "x").assertStatus(400);
            action(caseId, admin, null, "RETRY_REFUND", "x").assertStatus(400);
            action(caseId, admin, UUID.randomUUID().toString(), "RETRY_REFUND", "n".repeat(1001))
                    .assertStatus(400);
            assertThat(caseRow(caseId)).isEqualTo("REFUND_FAILED:AWAITING_OPERATOR:-");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM operator_action WHERE case_id = ?", Integer.class,
                    caseId)).as("refused requests store nothing").isZero();

            Response list = api.get("/api/v1/admin/reconciliation-cases?requiresOperator=true", admin).assertStatus(200);
            assertThat(list.body()).contains(caseId.toString());
            api.get("/api/v1/admin/reconciliation-cases", TOKENS.customer(UUID.randomUUID().toString()))
                    .assertStatus(403);
        }

        @Test
        void retryRefundIsRefusedWhenThePaymentIsNotRefundFailed() {
            UUID orderId = refundFailed();
            UUID caseId = openCase(orderId);
            inventory(orderId, 2, "RESTOCKED");
            payment(orderId, 2, "REFUNDED", total(orderId));

            Response response = action(caseId, TOKENS.admin(UUID.randomUUID().toString()), UUID.randomUUID().toString(),
                    "RETRY_REFUND", "retry").assertStatus(409);
            assertThat(response.json().path("outcome").asString()).isEqualTo("REJECTED");
            assertThat(count(commands(orderId), "RefundPayment")).isEqualTo(1);
            assertThat(caseRow(caseId)).isEqualTo("REFUND_FAILED:AWAITING_OPERATOR:-");
        }

        @Test
        void handoffToCancellationFencesBeforeAnyCompensation() {
            UUID orderId = place();
            new Participants(orderId).fenced().reserved().authorized().committed();
            UUID caseId = exhaust(orderId, "CAPTURE_PAYMENT");
            inventory(orderId, 1, "COMMITTED");
            payment(orderId, 1, "CAPTURED", total(orderId).add(BigDecimal.TEN));
            run(caseId);
            assertThat(caseRow(caseId)).isEqualTo("INTENT_CONFLICT:AWAITING_OPERATOR:-");

            action(caseId, TOKENS.admin(UUID.randomUUID().toString()), UUID.randomUUID().toString(),
                    "HANDOFF_TO_CANCELLATION", "Amount mismatch: refund the customer").assertStatus(200);

            assertThat(sagas(orderId)).containsExactly("PLACEMENT:HANDED_OFF:1",
                    "CANCELLATION:RUNNING:2:OPERATOR_HANDOFF");
            assertThat(orderStatus(orderId)).isEqualTo("CANCELLING");
            assertThat(commands(orderId)).endsWith("FenceOrder@2", "FenceOrder@2");
            Participants p = new Participants(orderId);
            p.fenced("COMMITTED", "CAPTURED");
            assertThat(commands(orderId)).contains("RefundPayment@2", "RestockInventory@2");
        }
    }

    // ---- quarantine and assigned intent (§6.8.8; F28, F34) ------------------------------------

    @Test
    void f34ACorruptedSagaIsQuarantinedAndAnAssignedSuccessorFencesBeforeCompensating() {
        UUID orderId = place();
        Participants p = new Participants(orderId).fenced().reserved().authorized();
        UUID caseId = exhaust(orderId, "COMMIT_INVENTORY");
        // Corruption: a compensation step inside a placement saga (fails V4).
        jdbc.update("INSERT INTO saga_step (saga_id, step, stage, status, operation_key) VALUES (?, 'VOID_PAYMENT', "
                + "'COMPENSATE', 'PENDING', 'corrupt')", activeSaga(orderId));
        inventory(orderId, 1, "RESERVED");
        payment(orderId, 1, "AUTHORIZED", total(orderId));
        List<String> before = commands(orderId);

        Result result = run(caseId);
        assertThat(result.cell()).isEqualTo("C1");
        assertThat(caseRow(caseId)).isEqualTo("INTENT_UNAVAILABLE:AWAITING_OPERATOR:-");
        assertThat(commands(orderId)).as("no command derived from unreadable intent").isEqualTo(before);

        String admin = TOKENS.admin(UUID.randomUUID().toString());
        assertThat(action(caseId, admin, UUID.randomUUID().toString(), "RETRY", "retry").status())
                .as("RETRY does not apply to INTENT_UNAVAILABLE").isEqualTo(409);
        action(caseId, admin, UUID.randomUUID().toString(), "ASSIGN_INTENT", "too early").assertStatus(409);

        Response quarantined = action(caseId, admin, UUID.randomUUID().toString(), "QUARANTINE_SAGA",
                "Saga row corrupted by a manual fix").assertStatus(200);
        assertThat(quarantined.json().path("outcome").asString()).isEqualTo("QUARANTINED");
        assertThat(sagas(orderId)).containsExactly("PLACEMENT:QUARANTINED:1");
        assertThat(orderStatus(orderId)).isEqualTo("PAYMENT_AUTHORIZED");
        assertThat(commands(orderId)).isEqualTo(before);

        // A late reply for the quarantined saga changes nothing (F34).
        p.committed();
        assertThat(orderStatus(orderId)).isEqualTo("PAYMENT_AUTHORIZED");

        action(caseId, admin, UUID.randomUUID().toString(), "ASSIGN_INTENT", "Cancel and release the funds")
                .assertStatus(200);
        assertThat(caseRow(caseId)).isEqualTo("INTENT_UNAVAILABLE:RESOLVED:ASSIGN_INTENT");
        assertThat(sagas(orderId)).containsExactly("PLACEMENT:QUARANTINED:1",
                "CANCELLATION:RUNNING:2:OPERATOR_ASSIGNED");
        assertThat(orderStatus(orderId)).isEqualTo("CANCELLING");
        assertThat(commands(orderId)).endsWith("FenceOrder@2", "FenceOrder@2");

        p.fenced("RESERVED", "AUTHORIZED");
        assertThat(commands(orderId)).contains("VoidPayment@2", "ReleaseInventory@2");
        p.voided();
        p.released();
        assertThat(orderStatus(orderId)).isEqualTo("CANCELLED");
        assertThat(sagas(orderId)).last().isEqualTo("CANCELLATION:COMPLETED:2:OPERATOR_ASSIGNED");
    }

    // ---- admin refund (F32, K3) -------------------------------------------------------------

    @Test
    void f32AdminRefundStartsExactlyOneRefundSagaPerOrder() {
        UUID orderId = confirmed();
        String admin = TOKENS.admin(UUID.randomUUID().toString());
        String key = UUID.randomUUID().toString();
        String path = "/api/v1/admin/orders/" + orderId + "/refund";

        api.post(path, TOKENS.customer(UUID.randomUUID().toString()), "", "Idempotency-Key", key).assertStatus(403);
        Response first = api.post(path, admin, "", "Idempotency-Key", key).assertStatus(202);
        assertThat(api.post(path, admin, "", "Idempotency-Key", key).assertStatus(202).header("Idempotent-Replayed"))
                .isEqualTo("true");
        assertThat(api.post(path, admin, "", "Idempotency-Key", UUID.randomUUID().toString()).status())
                .isEqualTo(409);
        assertThat(first.json().path("status").asString()).isEqualTo("REFUND_PENDING");
        assertThat(sagas(orderId)).containsExactly("PLACEMENT:COMPLETED:1", "REFUND:RUNNING:2:ADMIN_REFUND");

        Participants p = new Participants(orderId);
        p.fenced("COMMITTED", "CAPTURED");
        assertThat(commands(orderId)).endsWith("RefundPayment@2", "RestockInventory@2");
        p.refunded();
        assertThat(orderStatus(orderId)).isEqualTo("REFUND_PENDING");
        p.restocked();

        assertThat(orderStatus(orderId)).isEqualTo("REFUNDED");
        assertThat(sagas(orderId)).last().isEqualTo("REFUND:COMPLETED:2:ADMIN_REFUND");
        assertThat(events(orderId)).containsExactly("OrderConfirmed", "OrderRefunded");
    }

    // ---- invariant sweep and fence-only CLOSE (§6.8.6, §6.2.6) -------------------------------

    @Nested
    class SweepAndClose {

        @Test
        void aCancelledOrderWithHeldFundsGetsARepairSagaAndKeepsItsState() {
            UUID orderId = place();
            Participants p = new Participants(orderId).fenced().reserved();
            p.declined();
            p.fenced("RESERVED", "DECLINED");
            p.released();
            p.voided();
            assertThat(orderStatus(orderId)).isEqualTo("CANCELLED");

            inventory(orderId, 2, "RELEASED");
            payment(orderId, 2, "AUTHORIZED", total(orderId));
            double before = mismatchGauge();
            assertThat(sweep.check(orderId)).isEqualTo(InvariantSweep.Verdict.REPAIR_STARTED);
            assertThat(mismatchGauge()).as("outstanding while the repair runs").isEqualTo(before + 1);
            sweep.runOnce(0, Duration.ZERO);
            assertThat(mismatchGauge()).as("a later pass that finds nothing does not clear it").isEqualTo(before + 1);

            assertThat(orderStatus(orderId)).isEqualTo("CANCELLED");
            assertThat(sagas(orderId)).last().isEqualTo("CANCELLATION:RUNNING:3:INVARIANT_REPAIR");
            p.fenced("RELEASED", "AUTHORIZED");
            assertThat(commands(orderId)).last().isEqualTo("VoidPayment@3");
            p.voided();

            assertThat(sagas(orderId)).last().isEqualTo("CANCELLATION:COMPLETED:3:INVARIANT_REPAIR");
            assertThat(orderStatus(orderId)).isEqualTo("CANCELLED");
            assertThat(events(orderId)).as("not re-emitted for a repair").containsExactly("OrderCancelled");
            assertThat(mismatchGauge()).as("cleared once the repair completed").isEqualTo(before);
        }

        @Test
        void aFinalOrderThatHoldsItsInvariantIsLeftAlone() {
            UUID orderId = confirmed();
            inventory(orderId, 1, "COMMITTED");
            payment(orderId, 1, "CAPTURED", total(orderId));
            assertThat(sweep.check(orderId)).isEqualTo(InvariantSweep.Verdict.HOLDS);
            participants.forget(orderId);
            assertThat(sweep.check(orderId)).isEqualTo(InvariantSweep.Verdict.UNREACHABLE);
            assertThat(cases(orderId)).isEmpty();
        }

        @Test
        void r12CloseFencesBothParticipantsAndClosesOnlyOnceTheInvariantIsProven() {
            UUID orderId = confirmed();
            inventory(orderId, 1, "COMMITTED");
            payment(orderId, 1, "AUTHORIZED", total(orderId));
            double before = mismatchGauge();
            assertThat(sweep.check(orderId)).isEqualTo(InvariantSweep.Verdict.CASE_OPENED);
            assertThat(mismatchGauge()).isEqualTo(before + 1);
            sweep.runOnce(0, Duration.ZERO);
            assertThat(mismatchGauge()).as("the case keeps the order out of later passes, not out of the gauge")
                    .isEqualTo(before + 1);
            UUID caseId = openCase(orderId);
            assertThat(caseRow(caseId)).isEqualTo("INVARIANT_VIOLATION:AWAITING_OPERATOR:-");
            assertThat(orderStatus(orderId)).isEqualTo("CONFIRMED");
            String admin = TOKENS.admin(UUID.randomUUID().toString());

            Response fencing = action(caseId, admin, UUID.randomUUID().toString(), "CLOSE", "Captured manually")
                    .assertStatus(200);
            assertThat(fencing.json().path("outcome").asString()).isEqualTo("CLOSE_FENCING");
            assertThat(generation(orderId)).isEqualTo(2);
            assertThat(commands(orderId)).endsWith("FenceOrder@2", "FenceOrder@2");
            Map<String, Object> fence = jdbc.queryForMap("SELECT payload -> 'payload' ->> 'sagaId' AS saga, "
                    + "payload -> 'payload' ->> 'caseId' AS case_id, payload -> 'payload' ->> 'controlOperationId' AS op "
                    + "FROM outbox_message WHERE aggregate_id = ? AND message_type = 'FenceOrder' ORDER BY seq DESC "
                    + "LIMIT 1", orderId.toString());
            assertThat(fence.get("saga")).isNull();
            assertThat(fence).containsEntry("case_id", caseId.toString()).containsEntry("op", caseId.toString());

            // F38: one acknowledgement is lost; the overdue fence is re-issued with the same generation.
            Participants p = new Participants(orderId);
            inTransaction(() -> caseFences.fenced(p.envelope("OrderFenced", "x"), "INVENTORY", orderId, caseId,
                    caseId, 2));
            jdbc.update("UPDATE reconciliation_case SET fence_deadline_at = now() - interval '1 second' WHERE id = ?",
                    caseId);
            long fences = count(commands(orderId), "FenceOrder");
            reconciliationJob.runOnce();
            assertThat(count(commands(orderId), "FenceOrder")).as("only the payment fence again").isEqualTo(fences + 1);
            assertThat(commands(orderId)).last().isEqualTo("FenceOrder@2");
            assertThat(caseRow(caseId)).isEqualTo("INVARIANT_VIOLATION:AWAITING_OPERATOR:-");

            inTransaction(() -> caseFences.fenced(p.envelope("OrderFenced", "x"), "PAYMENT", orderId, caseId, caseId,
                    2));
            assertThat(caseRow(caseId)).as("due for verification").isEqualTo("INVARIANT_VIOLATION:OPEN:-");

            // Still violated after the fence: never closed.
            inventory(orderId, 2, "COMMITTED");
            payment(orderId, 2, "AUTHORIZED", total(orderId));
            assertThat(run(caseId).cell()).isEqualTo("I1");
            assertThat(caseRow(caseId)).isEqualTo("INTENT_CONFLICT:AWAITING_OPERATOR:-");
            assertThat(mismatchGauge()).as("relabelled, but the violation still stands").isEqualTo(before + 1);

            // The operator fixed the payment; a repeated CLOSE verifies with fresh queries.
            payment(orderId, 2, "CAPTURED", total(orderId));
            Response closed = action(caseId, admin, UUID.randomUUID().toString(), "CLOSE", "Verified with the PSP")
                    .assertStatus(200);
            assertThat(closed.json().path("outcome").asString()).isEqualTo("RESOLVED_CLOSE");
            assertThat(caseRow(caseId)).isEqualTo("INTENT_CONFLICT:RESOLVED:CLOSE");
            assertThat(orderStatus(orderId)).isEqualTo("CONFIRMED");
            assertThat(generation(orderId)).as("no further generation").isEqualTo(2);
            assertThat(mismatchGauge()).as("cleared once CLOSE proved the invariant").isEqualTo(before);
        }

        @Test
        void aRejectedCloseFenceNeedsAnOperator() {
            UUID orderId = confirmed();
            inventory(orderId, 1, "RESTOCKED");
            payment(orderId, 1, "CAPTURED", total(orderId));
            sweep.check(orderId);
            UUID caseId = openCase(orderId);
            action(caseId, TOKENS.admin(UUID.randomUUID().toString()), UUID.randomUUID().toString(), "CLOSE", "close")
                    .assertStatus(200);

            Participants p = new Participants(orderId);
            inTransaction(() -> caseFences.rejected(p.envelope("OrderFenceRejected", "x"), "PAYMENT", orderId, caseId,
                    "GENERATION_MISMATCH"));
            assertThat(caseRow(caseId)).isEqualTo("INTENT_CONFLICT:AWAITING_OPERATOR:-");
            assertThat(jdbc.queryForObject("SELECT fence_payment_status FROM reconciliation_case WHERE id = ?",
                    String.class, caseId)).isEqualTo("REJECTED");
        }
    }
}
