package com.dcp.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dcp.order.saga.SagaEngine.CancelOutcome;
import com.dcp.order.saga.SagaRepository;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Handoff to cancellation (§5.2.2, §6.2.6): one transaction hands the placement off, increments the
 * generation and emits only fences; compensations are derived after both acknowledgements (F2, F3,
 * F7, F12, F13, F15, F31, F35, F36, R11).
 */
class CancellationSagaIT extends AbstractOrderIT {

    @Autowired
    SagaRepository repository;

    private CancelOutcome cancel(UUID orderId) {
        return transactions.execute(s -> engine.cancel(repository.lockOrder(orderId).orElseThrow()));
    }

    @Test
    void aDeclinedPaymentHandsOffAndCompensatesOnlyAfterBothFences() {
        UUID orderId = place();
        Participants p = new Participants(orderId).fenced().reserved();

        p.declined();

        assertThat(orderStatus(orderId)).isEqualTo("CANCELLING");
        assertThat(generation(orderId)).isEqualTo(2);
        assertThat(sagas(orderId)).containsExactly("PLACEMENT:HANDED_OFF:1",
                "CANCELLATION:RUNNING:2:PAYMENT_DECLINED");
        assertThat(commands(orderId)).endsWith("FenceOrder@2", "FenceOrder@2");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM order_generation_event WHERE order_id = ? "
                + "AND previous_generation = 1 AND new_generation = 2 AND reason = 'PAYMENT_DECLINED'", Integer.class,
                orderId)).isEqualTo(1);

        p.inventoryFenced("RESERVED");
        assertThat(commands(orderId)).as("no compensation before both acknowledgements")
                .noneMatch(c -> c.startsWith("ReleaseInventory") || c.startsWith("VoidPayment"));
        p.paymentFenced("DECLINED");
        assertThat(commands(orderId)).endsWith("ReleaseInventory@2", "VoidPayment@2");

        p.released();
        assertThat(orderStatus(orderId)).isEqualTo("CANCELLING");
        p.voided();
        assertThat(orderStatus(orderId)).isEqualTo("CANCELLED");
        assertThat(sagas(orderId)).containsExactly("PLACEMENT:HANDED_OFF:1",
                "CANCELLATION:COMPLETED:2:PAYMENT_DECLINED");
        assertThat(events(orderId)).containsExactly("OrderCancelled");
        assertThat(jdbc.queryForObject("SELECT payload -> 'payload' ->> 'reason' FROM outbox_message "
                + "WHERE aggregate_id = ? AND message_type = 'OrderCancelled'", String.class, orderId.toString()))
                .isEqualTo("PAYMENT_DECLINED");
    }

    @Test
    void customerCancelBeforeAuthorizationReleasesWithoutVoiding() {
        UUID orderId = place();
        Participants p = new Participants(orderId).fenced().reserved();
        // Authorization was issued (the step is in flight) but never answered: it is voided anyway.
        assertThat(cancel(orderId)).isEqualTo(CancelOutcome.HANDED_OFF);
        p.fenced("RESERVED", null);
        assertThat(commands(orderId)).endsWith("ReleaseInventory@2", "VoidPayment@2");

        UUID pending = place();
        Participants q = new Participants(pending).fenced();
        assertThat(cancel(pending)).isEqualTo(CancelOutcome.HANDED_OFF);
        q.fenced(null, null);
        assertThat(commands(pending)).endsWith("ReleaseInventory@2");
        assertThat(stepStatus(pending, "VOID_PAYMENT")).isEqualTo("NOT_REQUIRED");
        q.released();
        assertThat(orderStatus(pending)).isEqualTo("CANCELLED");
    }

    @Test
    void aCancelWhilePlacementIsFencingIsHonouredOnlyAfterBothFences() {
        // A successor fence before generation 1 is accepted could be rejected as a generation mismatch.
        UUID orderId = place();
        Participants p = new Participants(orderId);

        assertThat(cancel(orderId)).isEqualTo(CancelOutcome.REQUESTED);
        assertThat(cancel(orderId)).as("idempotent").isEqualTo(CancelOutcome.REQUESTED);
        assertThat(generation(orderId)).isEqualTo(1);
        assertThat(sagas(orderId)).containsExactly("PLACEMENT:RUNNING:1");
        assertThat(commands(orderId)).containsExactly("FenceOrder@1", "FenceOrder@1");

        p.inventoryFenced(null);
        assertThat(generation(orderId)).isEqualTo(1);
        p.paymentFenced(null);

        assertThat(sagas(orderId)).containsExactly("PLACEMENT:HANDED_OFF:1", "CANCELLATION:RUNNING:2:CUSTOMER_CANCEL");
        assertThat(commands(orderId)).containsExactly("FenceOrder@1", "FenceOrder@1", "FenceOrder@2", "FenceOrder@2");
        p.fenced(null, null);
        p.released();
        assertThat(orderStatus(orderId)).isEqualTo("CANCELLED");
    }

    @Test
    void afterARestartWithFenceAndPreCommitDeadlinesOverdueTheFencesAreReissuedBeforeAnyHandoff() {
        UUID orderId = place();
        stepDue(orderId, "FENCE_INVENTORY");
        stepDue(orderId, "FENCE_PAYMENT");
        windowPassed(orderId);

        scheduler.runOnce();

        assertThat(generation(orderId)).as("no successor while generation 1 is unacknowledged").isEqualTo(1);
        assertThat(sagas(orderId)).containsExactly("PLACEMENT:RUNNING:1");
        assertThat(commands(orderId)).containsExactly("FenceOrder@1", "FenceOrder@1", "FenceOrder@1", "FenceOrder@1");

        // Both acknowledgements arrive after the deadline: the placement hands off instead of reserving.
        new Participants(orderId).fenced();
        assertThat(sagas(orderId)).containsExactly("PLACEMENT:HANDED_OFF:1",
                "CANCELLATION:RUNNING:2:PRE_COMMIT_DEADLINE");
        assertThat(commands(orderId)).noneMatch(c -> c.startsWith("ReserveInventory"));
        assertThat(commands(orderId)).endsWith("FenceOrder@2", "FenceOrder@2");
    }

    private void windowPassed(UUID orderId) {
        jdbc.execute("ALTER TABLE saga_instance DISABLE TRIGGER saga_instance_guard");
        try {
            jdbc.update("UPDATE saga_instance SET window_deadline_at = now() - interval '1 second' WHERE order_id = ?",
                    orderId);
        } finally {
            jdbc.execute("ALTER TABLE saga_instance ENABLE TRIGGER saga_instance_guard");
        }
    }

    @Test
    void customerCancelIsIdempotentAndRefusedOncePastAuthorization() {
        UUID orderId = place();
        new Participants(orderId).fenced();
        assertThat(cancel(orderId)).isEqualTo(CancelOutcome.HANDED_OFF);
        assertThat(cancel(orderId)).as("F31: already cancelling").isEqualTo(CancelOutcome.ALREADY_CANCELLING);
        assertThat(sagas(orderId)).hasSize(2);

        UUID authorized = place();
        new Participants(authorized).fenced().reserved().authorized();
        assertThat(cancel(authorized)).isEqualTo(CancelOutcome.CONFLICT);
        assertThat(orderStatus(authorized)).isEqualTo("PAYMENT_AUTHORIZED");
    }

    @Test
    void customerCancelIsRefusedWhileAReconciliationCaseIsOpen() {
        UUID orderId = place();
        new Participants(orderId).inventoryFencedAt(5);
        assertThat(cancel(orderId)).isEqualTo(CancelOutcome.CONFLICT);
        assertThat(sagas(orderId)).containsExactly("PLACEMENT:SUSPENDED:1");
    }

    @Test
    void aFailedCommitVoidsAndReleases() {
        UUID orderId = place();
        Participants p = new Participants(orderId).fenced().reserved().authorized();

        p.commitFailed("RESERVATION_EXPIRED");
        p.fenced("EXPIRED", "AUTHORIZED");

        assertThat(sagas(orderId)).last().isEqualTo("CANCELLATION:RUNNING:2:COMMIT_FAILED");
        assertThat(commands(orderId)).endsWith("ReleaseInventory@2", "VoidPayment@2");
        p.voided();
        p.released();
        assertThat(orderStatus(orderId)).isEqualTo("CANCELLED");
    }

    @Test
    void aFailedCaptureRestocksAndVoids() {
        UUID orderId = place();
        Participants p = new Participants(orderId).fenced().reserved().authorized().committed();

        p.captureFailed();
        p.fenced("COMMITTED", "AUTHORIZED");

        assertThat(sagas(orderId)).last().isEqualTo("CANCELLATION:RUNNING:2:CAPTURE_FAILED");
        assertThat(commands(orderId)).endsWith("RestockInventory@2", "VoidPayment@2");
        p.restocked();
        p.voided();
        assertThat(orderStatus(orderId)).isEqualTo("CANCELLED");
    }

    @Test
    void aVoidOfCapturedFundsBecomesARefundInTheSameCancellation() {
        UUID orderId = place();
        Participants p = new Participants(orderId).fenced().reserved().authorized().committed();
        p.captureFailed();
        p.fenced("COMMITTED", "AUTHORIZED");

        p.voidRejected();

        assertThat(stepStatus(orderId, "VOID_PAYMENT")).isEqualTo("FAILED");
        assertThat(commands(orderId)).last().isEqualTo("RefundPayment@2");
        p.restocked();
        assertThat(orderStatus(orderId)).as("never CANCELLED while funds are captured").isEqualTo("CANCELLING");
        p.refunded();
        assertThat(orderStatus(orderId)).isEqualTo("CANCELLED");
        assertThat(sagas(orderId)).last().isEqualTo("CANCELLATION:COMPLETED:2:CAPTURE_FAILED");
    }

    @Test
    void aPermanentRefundFailureNeedsAnOperatorButTheInventoryStepStillCompletes() {
        UUID orderId = place();
        Participants p = new Participants(orderId).fenced().reserved().authorized().committed();
        p.captureFailed();
        p.fenced("COMMITTED", "CAPTURED");
        assertThat(commands(orderId)).endsWith("RestockInventory@2", "RefundPayment@2");

        p.refundFailed();
        p.restocked();

        assertThat(cases(orderId)).containsExactly("REFUND_FAILED:AWAITING_OPERATOR");
        assertThat(sagas(orderId)).last().isEqualTo("CANCELLATION:SUSPENDED:2:CAPTURE_FAILED");
        assertThat(stepStatus(orderId, "RESTOCK_INVENTORY")).isEqualTo("SUCCEEDED");
        assertThat(orderStatus(orderId)).isEqualTo("CANCELLING");
    }

    @Test
    void theFenceSnapshotDecidesCompensationForEffectsThePlacementNeverSaw() {
        // F36: the commit committed before the successor fence, but its reply was lost.
        UUID orderId = place();
        Participants p = new Participants(orderId).fenced().reserved().authorized();
        p.commitFailed("RESERVATION_EXPIRED");
        p.fenced("COMMITTED", "AUTHORIZED");
        assertThat(commands(orderId)).endsWith("RestockInventory@2", "VoidPayment@2");
    }

    @Test
    void insufficientLeaseHandsOffInsteadOfCommitting() {
        UUID orderId = place();
        Participants p = new Participants(orderId).fenced().reserved();
        // F35: leave less than required-commit-lease (152 s by default), measured in database time.
        jdbc.execute("ALTER TABLE saga_instance DISABLE TRIGGER saga_instance_guard");
        try {
            jdbc.update("UPDATE saga_instance SET lease_expires_at = now() + interval '151 seconds' WHERE order_id = ?",
                    orderId);
        } finally {
            jdbc.execute("ALTER TABLE saga_instance ENABLE TRIGGER saga_instance_guard");
        }

        p.authorized();

        assertThat(commands(orderId)).noneMatch(c -> c.startsWith("CommitInventory"));
        assertThat(stepStatus(orderId, "AUTHORIZE_PAYMENT")).isEqualTo("SUCCEEDED");
        assertThat(sagas(orderId)).containsExactly("PLACEMENT:HANDED_OFF:1",
                "CANCELLATION:RUNNING:2:INSUFFICIENT_LEASE");
        p.fenced("RESERVED", "AUTHORIZED");
        assertThat(commands(orderId)).endsWith("ReleaseInventory@2", "VoidPayment@2");
    }

    @Test
    void anExpiredReservationHandsOffBeforeAuthorizationButNotAfter() {
        UUID early = place();
        Participants p = new Participants(early).fenced().reserved();
        p.apply(engine::reservationExpired, "InventoryReservationExpired", new com.dcp.events.inventory
                .InventoryMessages.InventoryReservationExpired(early, UUID.randomUUID(), 1, java.time.Instant.now()));
        assertThat(sagas(early)).last().isEqualTo("CANCELLATION:RUNNING:2:RESERVATION_EXPIRED");

        // From PAYMENT_AUTHORIZED a commit may be in flight: wait for its definitive reply (§6.5).
        UUID late = place();
        Participants q = new Participants(late).fenced().reserved().authorized();
        q.apply(engine::reservationExpired, "InventoryReservationExpired", new com.dcp.events.inventory
                .InventoryMessages.InventoryReservationExpired(late, UUID.randomUUID(), 1, java.time.Instant.now()));
        assertThat(sagas(late)).containsExactly("PLACEMENT:RUNNING:1");
        assertThat(observations(late, "INFORMATIONAL")).isEqualTo(1);
    }

    @Test
    void lateRepliesForTheHandedOffPlacementNeverMoveTheOrder() {
        UUID orderId = place();
        Participants p = new Participants(orderId).fenced().reserved();
        assertThat(cancel(orderId)).isEqualTo(CancelOutcome.HANDED_OFF);

        p.authorized();

        assertThat(orderStatus(orderId)).isEqualTo("CANCELLING");
        assertThat(observations(orderId, "STALE_SAGA")).isEqualTo(1);
    }

    @Test
    void concurrentHandoffTriggersProduceExactlyOneCancellation() throws Exception {
        // F31: customer cancel, PaymentDeclined and the pre-commit deadline race for 30 orders.
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            UUID orderId = place();
            new Participants(orderId).fenced().reserved();
            jdbc.execute("ALTER TABLE saga_instance DISABLE TRIGGER saga_instance_guard");
            jdbc.update("UPDATE saga_instance SET window_deadline_at = now() - interval '1 second' WHERE order_id = ?",
                    orderId);
            jdbc.execute("ALTER TABLE saga_instance ENABLE TRIGGER saga_instance_guard");
            ids.add(orderId);
        }
        ExecutorService pool = Executors.newFixedThreadPool(12);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (UUID orderId : ids) {
                Participants p = new Participants(orderId);
                List<Callable<Object>> racers = List.of(
                        () -> { start.await(); return cancel(orderId); },
                        () -> { start.await(); p.declined(); return null; },
                        () -> { start.await(); inTransaction(() -> engine.preCommitDeadline(orderId)); return null; });
                for (Callable<Object> racer : racers) {
                    futures.add(pool.submit(racer));
                }
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get();
            }
        } finally {
            pool.shutdownNow();
        }
        for (UUID orderId : ids) {
            List<String> sagas = sagas(orderId);
            assertThat(sagas).hasSize(2);
            assertThat(sagas.get(0)).isEqualTo("PLACEMENT:HANDED_OFF:1");
            assertThat(sagas.get(1)).startsWith("CANCELLATION:RUNNING:2:");
            assertThat(generation(orderId)).isEqualTo(2);
            assertThat(commands(orderId)).filteredOn(c -> c.equals("FenceOrder@2")).hasSize(2);
        }
    }

    @Test
    void theDatabaseRejectsASecondActiveSagaAndChangesToPersistedIntent() {
        // R11 backstops: the partial unique index (I6) and the immutability trigger (§6.2.3).
        UUID orderId = place();
        UUID sagaId = jdbc.queryForObject("SELECT id FROM saga_instance WHERE order_id = ?", UUID.class, orderId);
        assertThatThrownBy(() -> jdbc.update("INSERT INTO saga_instance (id, order_id, saga_generation, saga_type, "
                + "trigger, target_outcome, predecessor_saga_id, status, current_step) VALUES (?, ?, 2, 'CANCELLATION', "
                + "'CUSTOMER_CANCEL', 'CANCELLED', ?, 'RUNNING', 'FENCE_PARTICIPANTS')", UUID.randomUUID(), orderId,
                sagaId)).hasMessageContaining("saga_one_active_per_order");
        assertThatThrownBy(() -> jdbc.update("UPDATE saga_instance SET target_outcome = 'CANCELLED', "
                + "saga_type = 'CANCELLATION' WHERE id = ?", sagaId)).hasMessageContaining("immutable");
        assertThatThrownBy(() -> jdbc.update("INSERT INTO saga_instance (id, order_id, saga_generation, saga_type, "
                + "trigger, target_outcome, status, current_step) VALUES (?, ?, 9, 'CANCELLATION', 'ADMIN_REFUND', "
                + "'CONFIRMED', 'COMPLETED', 'DONE')", UUID.randomUUID(), orderId)).hasMessageContaining("saga_");
        jdbc.update("UPDATE saga_instance SET status = 'HANDED_OFF', version = version + 1 WHERE id = ?", sagaId);
        assertThatThrownBy(() -> jdbc.update("UPDATE saga_instance SET status = 'RUNNING' WHERE id = ?", sagaId))
                .hasMessageContaining("is final");
        assertThatThrownBy(() -> jdbc.update("UPDATE order_generation_event SET reason = 'x' WHERE order_id = ?",
                orderId)).hasMessageContaining("append-only");
    }
}
