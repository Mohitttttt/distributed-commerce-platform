package com.dcp.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dcp.events.payment.PaymentMessages.FenceOrder;
import com.dcp.events.payment.PaymentMessages.OrderFenceRejected;
import com.dcp.events.payment.PaymentMessages.OrderFenced;
import com.dcp.events.payment.PaymentMessages.PaymentAuthorized;
import com.dcp.events.payment.PaymentMessages.PaymentCaptureFailed;
import com.dcp.events.payment.PaymentMessages.PaymentDeclined;
import com.dcp.events.payment.PaymentMessages.PaymentRefundFailed;
import com.dcp.events.payment.PaymentMessages.PaymentRefunded;
import com.dcp.events.payment.PaymentMessages.PaymentVoidRejected;
import com.dcp.events.payment.PaymentMessages.PaymentVoided;
import com.dcp.events.payment.PaymentMessages.StaleSagaCommandRejected;
import com.dcp.payment.command.Reply;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/**
 * The payment participant (PROJECT_SPEC.md §4.6, §5.3, §6.3): lifecycle, simulation rules,
 * tombstones, authorization expiry, asynchronous refunds with durable attempts, generation fencing
 * and receipts.
 */
class PaymentCommandsIT extends AbstractPaymentIT {

    @Test
    void authorizeThenCaptureWritesReceiptsAndReplies() {
        Saga saga = placement();

        Reply authorized = saga.authorize(AMOUNT).orElseThrow();
        assertThat(authorized.payload()).isInstanceOf(PaymentAuthorized.class);
        PaymentAuthorized a = authorized.payloadAs(PaymentAuthorized.class);
        assertThat(a.authorizationExpiresAt()).isAfter(java.time.Instant.now().plus(java.time.Duration.ofDays(6)));
        assertThat(saga.capture().orElseThrow().type()).isEqualTo("PaymentCaptured");

        assertThat(paymentStatus(saga.orderId)).contains("CAPTURED");
        assertThat(receipts(saga.orderId)).isEqualTo(2);
        assertThat(replies(saga.orderId)).containsExactly("OrderFenced", "PaymentAuthorized", "PaymentCaptured");
        assertThat(jdbc.queryForList("SELECT type FROM payment_operation o JOIN payment p ON p.id = o.payment_id "
                + "WHERE p.order_id = ? ORDER BY o.created_at", String.class, saga.orderId))
                .containsExactly("AUTHORIZE", "CAPTURE");
    }

    @Test
    void aReissuedCommandReplaysItsRecordedReplyWithoutASecondEffect() {
        Saga saga = placement();
        PaymentAuthorized first = saga.authorize(AMOUNT).orElseThrow().payloadAs(PaymentAuthorized.class);

        PaymentAuthorized again = saga.authorize(AMOUNT).orElseThrow().payloadAs(PaymentAuthorized.class);

        assertThat(again).isEqualTo(first);
        assertThat(receipts(saga.orderId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment WHERE order_id = ?", Integer.class, saga.orderId))
                .isEqualTo(1);
    }

    @Test
    void simulationRulesDeclineDeterministically() {
        Saga overLimit = placement();
        assertThat(overLimit.authorize(new BigDecimal("10000.01")).orElseThrow().payloadAs(PaymentDeclined.class)
                .reason()).isEqualTo("LIMIT_EXCEEDED");
        Saga magic = placement();
        assertThat(magic.authorize(new BigDecimal("666.66")).orElseThrow().payloadAs(PaymentDeclined.class).reason())
                .isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(paymentStatus(magic.orderId)).contains("DECLINED");

        Saga captureFails = placement();
        captureFails.authorize(new BigDecimal("777.77"));
        assertThat(captureFails.capture().orElseThrow().payloadAs(PaymentCaptureFailed.class).reason())
                .isEqualTo("CAPTURE_DECLINED");
        assertThat(paymentStatus(captureFails.orderId)).as("the hold remains for the void").contains("AUTHORIZED");
    }

    @Test
    void aVoidForAnUnknownOrderLeavesATombstoneThatDeclinesALateAuthorization() {
        // F21: the cancellation's void overtakes the placement's authorize.
        Saga saga = placement();
        assertThat(saga.voidPayment().orElseThrow().payloadAs(PaymentVoided.class).resultingStatus())
                .isEqualTo("VOIDED");

        PaymentDeclined declined = saga.authorize(AMOUNT).orElseThrow().payloadAs(PaymentDeclined.class);

        assertThat(declined.reason()).isEqualTo("ORDER_VOIDED");
        assertThat(paymentStatus(saga.orderId)).contains("VOIDED");
    }

    @Test
    void voidReleasesAHoldButIsRejectedOnceFundsAreCaptured() {
        Saga held = placement();
        held.authorize(AMOUNT);
        assertThat(held.voidPayment().orElseThrow().payloadAs(PaymentVoided.class).resultingStatus())
                .isEqualTo("VOIDED");
        assertThat(held.capture().orElseThrow().payloadAs(PaymentCaptureFailed.class).reason())
                .isEqualTo("PAYMENT_NOT_CAPTURABLE");

        Saga captured = placement();
        captured.authorize(AMOUNT);
        captured.capture();
        assertThat(captured.voidPayment().orElseThrow().payloadAs(PaymentVoidRejected.class).reason())
                .isEqualTo("ALREADY_CAPTURED");
        assertThat(paymentStatus(captured.orderId)).contains("CAPTURED");
    }

    @Test
    void anAuthorizationPastItsWindowCannotBeCapturedAndIsSweptToExpired() {
        Saga late = placement();
        late.authorize(AMOUNT);
        authorizationWindowPassed(late.orderId);
        assertThat(late.capture().orElseThrow().payloadAs(PaymentCaptureFailed.class).reason())
                .isEqualTo("AUTHORIZATION_EXPIRED");
        assertThat(paymentStatus(late.orderId)).contains("EXPIRED");

        Saga swept = placement();
        swept.authorize(AMOUNT);
        authorizationWindowPassed(swept.orderId);
        scheduler.runOnce();
        assertThat(paymentStatus(swept.orderId)).contains("EXPIRED");
        assertThat(swept.voidPayment().orElseThrow().payloadAs(PaymentVoided.class).resultingStatus())
                .as("no hold left to release").isEqualTo("EXPIRED");
    }

    @Test
    void aRefundIsPendingUntilItCompletesAndARetryNeverStartsASecondRefund() {
        Saga saga = captured(AMOUNT);
        UUID attempt = UUID.randomUUID();

        assertThat(saga.refund(attempt, AMOUNT)).as("answered on completion").isEmpty();
        assertThat(paymentStatus(saga.orderId)).contains("REFUND_PENDING");
        // F32: the same attempt redelivered, and a new attempt while one is pending, reattach.
        assertThat(saga.refund(attempt, AMOUNT)).isEmpty();
        assertThat(saga.refund(UUID.randomUUID(), AMOUNT)).isEmpty();
        assertThat(attempts(saga.orderId)).isEqualTo(1);

        scheduler.runOnce();

        assertThat(paymentStatus(saga.orderId)).contains("REFUNDED");
        assertThat(replies(saga.orderId)).last().isEqualTo("PaymentRefunded");
        assertThat(saga.refund(attempt, AMOUNT).orElseThrow().payloadAs(PaymentRefunded.class).refundAttemptId())
                .as("the receipt replays the outcome").isEqualTo(attempt);
        assertThat(attempts(saga.orderId)).isEqualTo(1);
    }

    // ---- a pending refund against a successor fence (§4.6, §5.3) ----------------------------

    UUID pendingRefund(Saga saga) {
        UUID attempt = UUID.randomUUID();
        assertThat(saga.refund(attempt, AMOUNT)).isEmpty();
        assertThat(paymentStatus(saga.orderId)).contains("REFUND_PENDING");
        return attempt;
    }

    long paymentVersion(UUID orderId) {
        return jdbc.queryForObject("SELECT version FROM payment WHERE order_id = ?", Long.class, orderId);
    }

    /** The last reply's saga and generation, read from the outbox payload. */
    String lastReplyOwner(UUID orderId) {
        return jdbc.queryForObject("SELECT message_type || '@' || (p ->> 'sagaGeneration') || ':' || (p ->> 'sagaId') "
                + "FROM (SELECT message_type, seq, COALESCE(payload -> 'payload', payload) AS p FROM outbox_message "
                + "WHERE aggregate_id = ?) r ORDER BY seq DESC LIMIT 1", String.class, orderId.toString());
    }

    @Test
    void aPendingRefundFencedByASuccessorIsHeldUntilTheSuccessorAdoptsIt() {
        Saga cancellation = captured(AMOUNT);
        UUID attempt = pendingRefund(cancellation);
        Saga assigned = new Saga(cancellation.orderId, 2); // e.g. OPERATOR_ASSIGNED after quarantine
        OrderFenced fenced = assigned.fence().payloadAs(OrderFenced.class);
        assertThat(fenced.snapshot().payment().status()).isEqualTo("REFUND_PENDING");
        // The fence stamps its generation on the payment row; from here on nothing may change it.
        long version = paymentVersion(cancellation.orderId);

        scheduler.runOnce();
        scheduler.runOnce();

        assertThat(paymentStatus(cancellation.orderId)).as("the old generation changes nothing")
                .contains("REFUND_PENDING");
        assertThat(paymentVersion(cancellation.orderId)).isEqualTo(version);
        assertThat(replies(cancellation.orderId)).doesNotContain("PaymentRefunded", "PaymentRefundFailed");
        assertThat(cancellation.refund(attempt, AMOUNT).orElseThrow().type())
                .as("the superseded saga's re-issue is stale").isEqualTo("StaleSagaCommandRejected");

        // The successor re-issues RefundPayment (cells X10–X12/Y3–Y4): it adopts the same attempt.
        assertThat(assigned.refund(UUID.randomUUID(), AMOUNT)).isEmpty();
        assertThat(attempts(cancellation.orderId)).as("never a second refund").isEqualTo(1);
        scheduler.runOnce();

        assertThat(paymentStatus(cancellation.orderId)).contains("REFUNDED");
        assertThat(lastReplyOwner(cancellation.orderId)).isEqualTo("PaymentRefunded@2:" + assigned.sagaId);
        assertThat(jdbc.queryForList("SELECT saga_generation || ':' || saga_id || ':' || outcome FROM "
                + "participant_operation_receipt WHERE order_id = ? AND command_type = 'RefundPayment' "
                + "ORDER BY saga_generation", String.class, cancellation.orderId)).containsExactly(
                "1:" + cancellation.sagaId + ":StaleSagaCommandRejected", "2:" + assigned.sagaId + ":PaymentRefunded");
        assertThat(jdbc.queryForList("SELECT o.type FROM payment_operation o JOIN payment p ON p.id = o.payment_id "
                + "WHERE p.order_id = ? AND o.type LIKE 'REFUND%' ORDER BY o.created_at", String.class,
                cancellation.orderId)).containsExactly("REFUND_START", "REFUND_ADOPT", "REFUND");
    }

    /** Waits until another session is blocked on a row lock (the deterministic interleaving point). */
    void awaitLockWaiter() throws InterruptedException {
        for (int i = 0; i < 200; i++) {
            if (jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' "
                    + "AND datname = current_database()", Integer.class) > 0) {
                return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("no session blocked on the fence lock");
    }

    @Test
    void aFenceCommittingWhileTheCompletionWaitsOnItsLockHoldsTheRefund() throws Exception {
        Saga cancellation = captured(AMOUNT);
        UUID attempt = pendingRefund(cancellation);
        Saga assigned = new Saga(cancellation.orderId, 2);
        CountDownLatch fenceApplied = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Reply> fence = pool.submit(() -> transactions.execute(s -> {
                Reply reply = commands.fence(envelope("FenceOrder", new FenceOrder(assigned.orderId, 1, 2,
                        assigned.sagaId, assigned.sagaId, null, "FENCE_PAYMENT")));
                fenceApplied.countDown();
                await(release);
                return reply;
            }));
            fenceApplied.await();
            Future<?> completion = pool.submit(() -> transactions.executeWithoutResult(s ->
                    commands.completeRefund(attempt)));
            awaitLockWaiter();
            release.countDown();
            assertThat(fence.get().type()).isEqualTo("OrderFenced");
            completion.get();
        } finally {
            pool.shutdownNow();
        }
        assertThat(paymentStatus(cancellation.orderId)).contains("REFUND_PENDING");
        assertThat(replies(cancellation.orderId)).doesNotContain("PaymentRefunded", "PaymentRefundFailed");
    }

    @Test
    void aCompletionCommittingWhileTheFenceWaitsOnItsLockIsVisibleInTheFenceSnapshot() throws Exception {
        Saga cancellation = captured(AMOUNT);
        UUID attempt = pendingRefund(cancellation);
        Saga assigned = new Saga(cancellation.orderId, 2);
        CountDownLatch completed = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        Reply fenced;
        try {
            Future<?> completion = pool.submit(() -> transactions.executeWithoutResult(s -> {
                commands.completeRefund(attempt);
                completed.countDown();
                await(release);
            }));
            completed.await();
            Future<Reply> fence = pool.submit(() -> assigned.fence());
            awaitLockWaiter();
            release.countDown();
            completion.get();
            fenced = fence.get();
        } finally {
            pool.shutdownNow();
        }
        assertThat(paymentStatus(cancellation.orderId)).contains("REFUNDED");
        assertThat(fenced.payloadAs(OrderFenced.class).snapshot().payment().status()).isEqualTo("REFUNDED");
        assertThat(assigned.refund(UUID.randomUUID(), AMOUNT).orElseThrow().type())
                .as("the successor's refund is answered from the settled state").isEqualTo("PaymentRefunded");
    }

    static void await(CountDownLatch latch) {
        try {
            if (!latch.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
                throw new IllegalStateException("latch timed out");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @Test
    void aFailedRefundIsRetriedOnlyWithAFreshAttempt() {
        Saga saga = captured(new BigDecimal("888.88"));
        UUID first = UUID.randomUUID();
        saga.refund(first, new BigDecimal("888.88"));
        scheduler.runOnce();
        assertThat(paymentStatus(saga.orderId)).contains("REFUND_FAILED");
        assertThat(replies(saga.orderId)).last().isEqualTo("PaymentRefundFailed");

        Saga operator = new Saga(saga.orderId, 1);
        assertThat(operator.refund(first, new BigDecimal("888.88")).orElseThrow()
                .payloadAs(PaymentRefundFailed.class).reason()).as("a spent attempt is not run again")
                .isEqualTo("REFUND_FAILED");
        assertThat(operator.refund(UUID.randomUUID(), new BigDecimal("888.88"))).isEmpty();
        assertThat(paymentStatus(saga.orderId)).contains("REFUND_PENDING");
        assertThat(attempts(saga.orderId)).isEqualTo(2);
    }

    @Test
    void aRefundOfTheWrongAmountOrOfUncapturedFundsFails() {
        Saga saga = captured(AMOUNT);
        assertThat(saga.refund(UUID.randomUUID(), new BigDecimal("1.00")).orElseThrow()
                .payloadAs(PaymentRefundFailed.class).reason()).isEqualTo("AMOUNT_MISMATCH");
        Saga held = placement();
        held.authorize(AMOUNT);
        assertThat(held.refund(UUID.randomUUID(), AMOUNT).orElseThrow().payloadAs(PaymentRefundFailed.class).reason())
                .isEqualTo("NOT_CAPTURED");
        assertThat(paymentStatus(saga.orderId)).contains("CAPTURED");
    }

    @Test
    void commandsWithoutAFenceOrAtAnotherGenerationAreRejectedBeforeAnyLookup() {
        Saga unfenced = new Saga(UUID.randomUUID(), 1);
        StaleSagaCommandRejected rejected = unfenced.authorize(AMOUNT).orElseThrow()
                .payloadAs(StaleSagaCommandRejected.class);
        assertThat(rejected.acceptedGeneration()).isZero();
        assertThat(paymentStatus(unfenced.orderId)).isEmpty();

        Saga placement = placement();
        placement.authorize(AMOUNT);
        Saga cancellation = new Saga(placement.orderId, 2);
        cancellation.fence();
        assertThat(placement.capture().orElseThrow().payloadAs(StaleSagaCommandRejected.class).acceptedGeneration())
                .isEqualTo(2);
        assertThat(paymentStatus(placement.orderId)).contains("AUTHORIZED");
        assertThat(cancellation.voidPayment().orElseThrow().payloadAs(PaymentVoided.class).resultingStatus())
                .isEqualTo("VOIDED");
    }

    @Test
    void fencesAdvanceByExactlyOneAndCarryThePaymentSnapshot() {
        Saga placement = placement();
        placement.authorize(AMOUNT);
        Saga cancellation = new Saga(placement.orderId, 2);

        OrderFenced fenced = cancellation.fence().payloadAs(OrderFenced.class);

        assertThat(fenced.acceptedGeneration()).isEqualTo(2);
        assertThat(fenced.snapshot().payment().status()).isEqualTo("AUTHORIZED");
        assertThat(fenced.snapshot().receipts()).extracting(r -> r.commandType()).containsExactly("AuthorizePayment");
        assertThat(cancellation.fence().payloadAs(OrderFenced.class).acceptedGeneration()).as("duplicate").isEqualTo(2);
        Saga skipping = new Saga(placement.orderId, 4);
        assertThat(skipping.fenceFrom(3, UUID.randomUUID()).payloadAs(OrderFenceRejected.class).reason())
                .isEqualTo("GENERATION_MISMATCH");
    }

    @Test
    void anOldGenerationCaptureRacingTheSuccessorFenceEitherCommitsFirstOrIsRejected() throws Exception {
        // F37 for Payment: both lock the PaymentOrderFence row; the fence snapshot shows a capture that won.
        List<Saga> placements = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            Saga saga = placement();
            saga.authorize(AMOUNT);
            placements.add(saga);
        }
        ExecutorService pool = Executors.newFixedThreadPool(12);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Optional<Reply>>> captures = new ArrayList<>();
        List<Future<Reply>> fences = new ArrayList<>();
        try {
            for (Saga saga : placements) {
                Saga successor = new Saga(saga.orderId, 2);
                captures.add(pool.submit(() -> {
                    start.await();
                    return saga.capture();
                }));
                fences.add(pool.submit(() -> {
                    start.await();
                    return successor.fence();
                }));
            }
            start.countDown();
            for (int i = 0; i < placements.size(); i++) {
                Reply capture = captures.get(i).get().orElseThrow();
                OrderFenced fenced = fences.get(i).get().payloadAs(OrderFenced.class);
                String status = paymentStatus(placements.get(i).orderId).orElseThrow();
                if (capture.type().equals("PaymentCaptured")) {
                    assertThat(fenced.snapshot().payment().status()).isEqualTo("CAPTURED");
                    assertThat(status).isEqualTo("CAPTURED");
                } else {
                    assertThat(capture.type()).isEqualTo("StaleSagaCommandRejected");
                    assertThat(fenced.snapshot().payment().status()).isEqualTo("AUTHORIZED");
                    assertThat(status).isEqualTo("AUTHORIZED");
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void historyIsAppendOnly() {
        Saga saga = captured(AMOUNT);
        assertThatThrownBy(() -> jdbc.update("UPDATE participant_operation_receipt SET outcome = 'x' WHERE order_id = ?",
                saga.orderId)).hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.update("DELETE FROM payment_operation WHERE payment_id = (SELECT id FROM payment "
                + "WHERE order_id = ?)", saga.orderId)).hasMessageContaining("append-only");
    }

    private Saga captured(BigDecimal amount) {
        Saga saga = placement();
        saga.authorize(amount);
        saga.capture();
        return saga;
    }

    private int attempts(UUID orderId) {
        return jdbc.queryForObject("SELECT count(*) FROM refund_attempt WHERE order_id = ?", Integer.class, orderId);
    }
}
