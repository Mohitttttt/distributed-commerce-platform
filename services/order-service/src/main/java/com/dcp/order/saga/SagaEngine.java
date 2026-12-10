package com.dcp.order.saga;

import com.dcp.events.MessageEnvelope;
import com.dcp.events.inventory.InventoryContracts;
import com.dcp.events.inventory.InventoryMessages;
import com.dcp.events.order.OrderEvents;
import com.dcp.events.order.OrderEvents.OrderOutcome;
import com.dcp.events.order.OrderEvents.ReconciliationRequired;
import com.dcp.events.payment.PaymentContracts;
import com.dcp.events.payment.PaymentMessages;
import com.dcp.messaging.outbox.OutboxWriter;
import com.dcp.order.domain.CompensationPlan;
import com.dcp.order.domain.IntentValidation;
import com.dcp.order.domain.IntentValidation.SagaIntent;
import com.dcp.order.domain.ReconciliationBudget;
import com.dcp.order.domain.ReconciliationMatrix;
import com.dcp.order.domain.OrderStatus;
import com.dcp.order.domain.SagaStatus;
import com.dcp.order.domain.SagaTimings;
import com.dcp.order.domain.SagaType;
import com.dcp.order.domain.Step;
import com.dcp.order.domain.StepStatus;
import com.dcp.order.domain.Succession;
import com.dcp.order.domain.Trigger;
import com.dcp.order.saga.SagaRepository.OrderRow;
import com.dcp.order.saga.SagaRepository.SagaRow;
import com.dcp.order.saga.SagaRepository.StepRow;
import com.dcp.web.id.UuidV7;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The saga orchestrator (PROJECT_SPEC.md §6). Every method runs inside the caller's transaction (the
 * consumer's, the API's or the scheduler's) and starts by locking the order row, so all transitions
 * of one order are serialized (§6.1 principle 3) and commit together with their outbox commands.
 *
 * <p>A reply drives the saga only when its {@code sagaId}, {@code sagaGeneration} and {@code step}
 * match the active saga and that step is {@code IN_FLIGHT} (§6.3). Anything else is recorded in
 * {@code participant_observation} and changes nothing (F17, F27).
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
public class SagaEngine {

    public static final String ACTOR = "order-service";
    static final String AGGREGATE = "Order";
    static final Set<OrderStatus> CUSTOMER_CANCELLABLE = Set.of(OrderStatus.PENDING, OrderStatus.INVENTORY_RESERVED);

    private final SagaRepository repository;
    private final OutboxWriter outbox;
    private final JsonMapper json;
    private final SagaTimings timings;
    private final Clock clock;
    private final MeterRegistry meters;
    private final ReconciliationBudget budget;

    public SagaEngine(SagaRepository repository, OutboxWriter outbox, JsonMapper json, SagaTimings timings, Clock clock,
                      MeterRegistry meters, ReconciliationBudget budget) {
        this.repository = repository;
        this.outbox = outbox;
        this.json = json;
        this.timings = timings;
        this.clock = clock;
        this.meters = meters;
        this.budget = budget;
    }

    // =============================================================================================
    // Creation and handoff
    // =============================================================================================

    /** The generation-1 placement at {@code FENCE_PARTICIPANTS}, in the order-creation transaction. */
    public UUID startPlacement(UUID orderId) {
        UUID sagaId = UuidV7.generate(clock);
        repository.insertPlacement(sagaId, orderId, timings.preCommitDeadline(), timings.leaseAfterCreation());
        repository.insertGenerationEvent(orderId, 0, 1, Trigger.ORDER_PLACED.name(), ACTOR, null, null, sagaId);
        startFences(repository.findOrder(orderId).orElseThrow(), repository.findSaga(sagaId).orElseThrow(), null);
        return sagaId;
    }

    /**
     * The atomic placement → cancellation handoff (§6.2.6): the placement leaves the active set, its
     * case (if any) is resolved, the generation is incremented once, and the cancellation is inserted
     * at {@code FENCE_PARTICIPANTS} with only the two {@code FenceOrder} commands.
     */
    public UUID handoff(OrderRow order, SagaRow placement, Trigger trigger, UUID causationId) {
        Succession.requireHandoff(order.status(), placement.type(), placement.status(), trigger);
        repository.setSagaStatus(placement, SagaStatus.HANDED_OFF, null, placement.currentStep());
        repository.unresolvedCase(order.id()).filter(c -> placement.id().equals(c.sagaId())).ifPresent(c -> {
            repository.resolveCaseBySaga(placement.id(), "HANDOFF", ACTOR);
            repository.insertCaseEvent(UuidV7.generate(clock), c.id(), "RESOLVED_HANDOFF", ACTOR, null);
        });
        repository.requireNoActiveSaga(order.id());
        UUID successorId = UuidV7.generate(clock);
        long generation = repository.incrementGeneration(order.id(), order.status(), OrderStatus.CANCELLING,
                trigger.name(), ACTOR, null, placement.id(), successorId);
        repository.insertSuccessor(successorId, order.id(), generation, SagaType.CANCELLATION, trigger,
                placement.id(), timings.compensationRetryWindow());
        startFences(repository.findOrder(order.id()).orElseThrow(), repository.findSaga(successorId).orElseThrow(),
                causationId);
        meters.counter("saga_handoffs", "trigger", trigger.name()).increment();
        return successorId;
    }

    /** Customer cancel (F3, F31): handoff, idempotent acceptance, or conflict. */
    public CancelOutcome cancel(OrderRow lockedOrder) {
        Optional<SagaRow> active = repository.activeSaga(lockedOrder.id());
        if (active.isPresent() && active.get().type() == SagaType.CANCELLATION) {
            return CancelOutcome.ALREADY_CANCELLING;
        }
        if (active.isEmpty() || active.get().type() != SagaType.PLACEMENT
                || active.get().status() != SagaStatus.RUNNING || !CUSTOMER_CANCELLABLE.contains(lockedOrder.status())
                || repository.unresolvedCase(lockedOrder.id()).isPresent()) {
            return CancelOutcome.CONFLICT;
        }
        if (active.get().currentStep() == Step.Stage.FENCE_PARTICIPANTS) {
            // Generation 1 is not yet accepted by both participants: a successor fence now could be
            // rejected as a generation mismatch. The cancel is honoured once both fences are back.
            repository.requestHandoff(active.get().id(), Trigger.CUSTOMER_CANCEL);
            return CancelOutcome.REQUESTED;
        }
        handoff(lockedOrder, active.get(), Trigger.CUSTOMER_CANCEL, null);
        return CancelOutcome.HANDED_OFF;
    }

    /** {@code REQUESTED}: recorded while the placement is still fencing; applied when both fences are back. */
    public enum CancelOutcome { HANDED_OFF, REQUESTED, ALREADY_CANCELLING, CONFLICT }

    /**
     * Refund succession (§5.2.2, §6.2.6, F32): a {@code CONFIRMED} order with no active saga and no
     * unresolved case, whose placement completed {@code CONFIRMED} (or was quarantined and then closed
     * with I1 proven), moves to {@code REFUND_PENDING}; the {@code REFUND} saga starts by fencing.
     *
     * @return the refund saga, or empty when the order cannot be refunded now
     */
    public Optional<UUID> startRefund(OrderRow lockedOrder, String actor) {
        if (lockedOrder.status() != OrderStatus.CONFIRMED || repository.unresolvedCase(lockedOrder.id()).isPresent()) {
            return Optional.empty();
        }
        List<SagaRow> sagas = repository.sagasOf(lockedOrder.id());
        if (sagas.stream().anyMatch(s -> s.status().isActive())) {
            return Optional.empty();
        }
        Optional<SagaRow> placement = sagas.stream().filter(s -> s.type() == SagaType.PLACEMENT).findFirst();
        boolean confirmed = placement.isPresent() && placement.get().status() == SagaStatus.COMPLETED
                && "CONFIRMED".equals(placement.get().finalOutcome());
        boolean closedAfterQuarantine = placement.isPresent() && placement.get().status() == SagaStatus.QUARANTINED
                && repository.orderClosedWithInvariantProven(lockedOrder.id());
        if (!confirmed && !closedAfterQuarantine) {
            return Optional.empty();
        }
        repository.requireNoActiveSaga(lockedOrder.id());
        UUID refundId = UuidV7.generate(clock);
        long generation = repository.incrementGeneration(lockedOrder.id(), OrderStatus.CONFIRMED,
                OrderStatus.REFUND_PENDING, Trigger.ADMIN_REFUND.name(), actor, null, placement.get().id(), refundId);
        repository.insertSuccessor(refundId, lockedOrder.id(), generation, SagaType.REFUND, Trigger.ADMIN_REFUND,
                placement.get().id(), timings.compensationRetryWindow());
        startFences(reload(lockedOrder), repository.findSaga(refundId).orElseThrow(), null);
        meters.counter("order_refunds_started").increment();
        return Optional.of(refundId);
    }

    /**
     * Invariant repair (§6.8.6): a final {@code CANCELLED}/{@code REFUNDED} order that violates I2/I4
     * gets a repair saga of its owner's type; the order state does not change.
     */
    public UUID startRepair(OrderRow lockedOrder, SagaRow lastCompleted) {
        repository.requireNoActiveSaga(lockedOrder.id());
        SagaType type = lockedOrder.status().owner();
        UUID repairId = UuidV7.generate(clock);
        long generation = repository.incrementGeneration(lockedOrder.id(), lockedOrder.status(), lockedOrder.status(),
                Trigger.INVARIANT_REPAIR.name(), ACTOR, null, lastCompleted.id(), repairId);
        repository.insertSuccessor(repairId, lockedOrder.id(), generation, type, Trigger.INVARIANT_REPAIR,
                lastCompleted.id(), timings.compensationRetryWindow());
        startFences(reload(lockedOrder), repository.findSaga(repairId).orElseThrow(), null);
        meters.counter("order_invariant_repairs", "type", type.name()).increment();
        return repairId;
    }

    /**
     * {@code ASSIGN_INTENT} (§6.8.8 step 5): the successor's type comes from the order state's owner,
     * never from the quarantined row; a placement-owned order moves to {@code CANCELLING}. Only the two
     * fences are emitted; steps are derived from their snapshots.
     */
    public UUID assignIntent(OrderRow lockedOrder, UUID quarantinedSagaId, UUID caseId, String actor) {
        boolean placementOwned = OrderStatus.HANDOFF_SOURCES.contains(lockedOrder.status());
        SagaType type = placementOwned ? SagaType.CANCELLATION : lockedOrder.status().owner();
        if (type == SagaType.PLACEMENT) {
            throw new IllegalStateException("A " + lockedOrder.status() + " order gets no assigned saga; use CLOSE");
        }
        repository.requireNoActiveSaga(lockedOrder.id());
        OrderStatus target = placementOwned ? OrderStatus.CANCELLING : lockedOrder.status();
        UUID sagaId = UuidV7.generate(clock);
        long generation = repository.incrementGeneration(lockedOrder.id(), lockedOrder.status(), target,
                Trigger.OPERATOR_ASSIGNED.name(), actor, caseId, quarantinedSagaId, sagaId);
        repository.insertSuccessor(sagaId, lockedOrder.id(), generation, type, Trigger.OPERATOR_ASSIGNED,
                quarantinedSagaId, timings.compensationRetryWindow());
        startFences(reload(lockedOrder), repository.findSaga(sagaId).orElseThrow(), null);
        return sagaId;
    }

    // =============================================================================================
    // Replies
    // =============================================================================================

    public void inventoryFenced(MessageEnvelope<InventoryMessages.OrderFenced> envelope) {
        InventoryMessages.OrderFenced r = envelope.payload();
        onReply(envelope, r.orderId(), r.sagaId(), null, r.step(),
                ctx -> fenced(ctx, r.controlOperationId(), r.acceptedGeneration()));
    }

    public void paymentFenced(MessageEnvelope<PaymentMessages.OrderFenced> envelope) {
        PaymentMessages.OrderFenced r = envelope.payload();
        onReply(envelope, r.orderId(), r.sagaId(), null, r.step(),
                ctx -> fenced(ctx, r.controlOperationId(), r.acceptedGeneration()));
    }

    public void inventoryFenceRejected(MessageEnvelope<InventoryMessages.OrderFenceRejected> envelope) {
        InventoryMessages.OrderFenceRejected r = envelope.payload();
        onReply(envelope, r.orderId(), r.sagaId(), null, r.step(), ctx -> {
            fenceOperation(ctx.step().step(), "rejected");
            conflict(ctx, "OrderFenceRejected");
        });
    }

    public void paymentFenceRejected(MessageEnvelope<PaymentMessages.OrderFenceRejected> envelope) {
        PaymentMessages.OrderFenceRejected r = envelope.payload();
        onReply(envelope, r.orderId(), r.sagaId(), null, r.step(), ctx -> {
            fenceOperation(ctx.step().step(), "rejected");
            conflict(ctx, "OrderFenceRejected");
        });
    }

    public void inventoryReserved(MessageEnvelope<InventoryMessages.InventoryReserved> envelope) {
        InventoryMessages.InventoryReserved r = envelope.payload();
        onReply(envelope, r.orderId(), r.sagaId(), r.sagaGeneration(), r.step(), ctx -> {
            succeed(ctx);
            advance(ctx, OrderStatus.INVENTORY_RESERVED, Step.AUTHORIZE_PAYMENT);
        });
    }

    public void inventoryReservationFailed(MessageEnvelope<InventoryMessages.InventoryReservationFailed> envelope) {
        InventoryMessages.InventoryReservationFailed r = envelope.payload();
        onReply(envelope, r.orderId(), r.sagaId(), r.sagaGeneration(), r.step(), ctx -> {
            fail(ctx);
            complete(ctx, OrderStatus.REJECTED, "REJECTED", OrderEvents.ORDER_REJECTED, r.reason());
        });
    }

    public void paymentAuthorized(MessageEnvelope<PaymentMessages.PaymentAuthorized> envelope) {
        PaymentMessages.PaymentAuthorized r = envelope.payload();
        onReply(envelope, r.orderId(), r.sagaId(), r.sagaGeneration(), r.step(), ctx -> {
            succeed(ctx);
            OrderStatus authorized = ctx.order().status().transitionTo(OrderStatus.PAYMENT_AUTHORIZED,
                    SagaType.PLACEMENT);
            repository.setOrderStatus(ctx.order().id(), ctx.order().status(), authorized);
            // §6.7.2: the first CommitInventory is issued only with enough lease left (database time).
            if (timings.leaseSufficientForCommit(ctx.saga().leaseExpiresAt(), repository.now())) {
                arm(reload(ctx.order()), reload(ctx.saga()), Step.COMMIT_INVENTORY, ctx.causationId());
            } else {
                handoff(reload(ctx.order()), reload(ctx.saga()), Trigger.INSUFFICIENT_LEASE, ctx.causationId());
            }
        });
    }

    public void paymentDeclined(MessageEnvelope<PaymentMessages.PaymentDeclined> envelope) {
        PaymentMessages.PaymentDeclined r = envelope.payload();
        onReply(envelope, r.orderId(), r.sagaId(), r.sagaGeneration(), r.step(), ctx -> {
            fail(ctx);
            handoff(ctx.order(), reload(ctx.saga()), Trigger.PAYMENT_DECLINED, ctx.causationId());
        });
    }

    public void inventoryCommitted(MessageEnvelope<InventoryMessages.InventoryCommitted> envelope) {
        InventoryMessages.InventoryCommitted r = envelope.payload();
        onReply(envelope, r.orderId(), r.sagaId(), r.sagaGeneration(), r.step(), ctx -> {
            succeed(ctx);
            advance(ctx, OrderStatus.INVENTORY_COMMITTED, Step.CAPTURE_PAYMENT);
        });
    }

    public void inventoryCommitFailed(MessageEnvelope<InventoryMessages.InventoryCommitFailed> envelope) {
        InventoryMessages.InventoryCommitFailed r = envelope.payload();
        onReply(envelope, r.orderId(), r.sagaId(), r.sagaGeneration(), r.step(), ctx -> {
            fail(ctx);
            handoff(ctx.order(), reload(ctx.saga()), Trigger.COMMIT_FAILED, ctx.causationId());
        });
    }

    public void paymentCaptured(MessageEnvelope<PaymentMessages.PaymentCaptured> envelope) {
        PaymentMessages.PaymentCaptured r = envelope.payload();
        onReply(envelope, r.orderId(), r.sagaId(), r.sagaGeneration(), r.step(), ctx -> {
            succeed(ctx);
            complete(ctx, OrderStatus.CONFIRMED, "CONFIRMED", OrderEvents.ORDER_CONFIRMED, null);
        });
    }

    public void paymentCaptureFailed(MessageEnvelope<PaymentMessages.PaymentCaptureFailed> envelope) {
        PaymentMessages.PaymentCaptureFailed r = envelope.payload();
        onReply(envelope, r.orderId(), r.sagaId(), r.sagaGeneration(), r.step(), ctx -> {
            fail(ctx);
            handoff(ctx.order(), reload(ctx.saga()), Trigger.CAPTURE_FAILED, ctx.causationId());
        });
    }

    public void inventoryReleased(MessageEnvelope<InventoryMessages.InventoryReleased> envelope) {
        InventoryMessages.InventoryReleased r = envelope.payload();
        onReply(envelope, r.orderId(), r.sagaId(), r.sagaGeneration(), r.step(), this::compensated);
    }

    public void inventoryRestocked(MessageEnvelope<InventoryMessages.InventoryRestocked> envelope) {
        InventoryMessages.InventoryRestocked r = envelope.payload();
        onReply(envelope, r.orderId(), r.sagaId(), r.sagaGeneration(), r.step(), this::compensated);
    }

    public void paymentVoided(MessageEnvelope<PaymentMessages.PaymentVoided> envelope) {
        PaymentMessages.PaymentVoided r = envelope.payload();
        onReply(envelope, r.orderId(), r.sagaId(), r.sagaGeneration(), r.step(), this::compensated);
    }

    public void paymentRefunded(MessageEnvelope<PaymentMessages.PaymentRefunded> envelope) {
        PaymentMessages.PaymentRefunded r = envelope.payload();
        onReply(envelope, r.orderId(), r.sagaId(), r.sagaGeneration(), r.step(), this::compensated);
    }

    /** F13: a void of captured funds becomes a refund in the same cancellation. */
    public void paymentVoidRejected(MessageEnvelope<PaymentMessages.PaymentVoidRejected> envelope) {
        PaymentMessages.PaymentVoidRejected r = envelope.payload();
        onReply(envelope, r.orderId(), r.sagaId(), r.sagaGeneration(), r.step(), ctx -> {
            fail(ctx);
            if (!"ALREADY_CAPTURED".equals(r.reason())) {
                openCase(ctx.order(), reload(ctx.saga()), "INTENT_CONFLICT", "AWAITING_OPERATOR",
                        observation(ctx), ctx.causationId());
                return;
            }
            SagaRow saga = reload(ctx.saga());
            if (repository.step(saga.id(), Step.REFUND_PAYMENT).isPresent()) {
                return;
            }
            repository.insertStep(saga.id(), Step.REFUND_PAYMENT, StepStatus.PENDING, null,
                    UuidV7.generate(clock).toString());
            issue(ctx.order(), saga, Step.REFUND_PAYMENT, ctx.causationId());
        });
    }

    /** F15: a permanent refund failure needs an operator; the inventory step continues. */
    public void paymentRefundFailed(MessageEnvelope<PaymentMessages.PaymentRefundFailed> envelope) {
        PaymentMessages.PaymentRefundFailed r = envelope.payload();
        onReply(envelope, r.orderId(), r.sagaId(), r.sagaGeneration(), r.step(), ctx -> {
            fail(ctx);
            openCase(ctx.order(), reload(ctx.saga()), "REFUND_FAILED", "AWAITING_OPERATOR", observation(ctx),
                    ctx.causationId());
        });
    }

    /**
     * A participant refused one of our commands as stale. For the active saga's in-flight step that
     * means the participant's generation differs from ours (F39): an operator must investigate.
     */
    public void staleRejected(MessageEnvelope<?> envelope, UUID orderId, UUID sagaId, long generation, String step) {
        onReply(envelope, orderId, sagaId, generation, step, ctx -> conflict(ctx, "StaleSagaCommandRejected"));
    }

    /**
     * Informational lease expiry (§6.5): hands off a placement that has not yet authorized payment;
     * from {@code PAYMENT_AUTHORIZED} on the saga waits for the definitive commit reply instead.
     */
    public void reservationExpired(MessageEnvelope<InventoryMessages.InventoryReservationExpired> envelope) {
        InventoryMessages.InventoryReservationExpired r = envelope.payload();
        Optional<OrderRow> order = repository.lockOrder(r.orderId());
        if (order.isEmpty()) {
            observe(envelope, r.orderId(), null, r.acceptedGeneration(), null, "UNKNOWN_ORDER");
            return;
        }
        Optional<SagaRow> active = repository.activeSaga(r.orderId());
        if (active.isPresent() && active.get().type() == SagaType.PLACEMENT
                && active.get().status() == SagaStatus.RUNNING && active.get().generation() == r.acceptedGeneration()
                && CUSTOMER_CANCELLABLE.contains(order.get().status())) {
            handoff(order.get(), active.get(), Trigger.RESERVATION_EXPIRED, envelope.messageId());
        } else {
            observe(envelope, r.orderId(), null, r.acceptedGeneration(), null, "INFORMATIONAL");
        }
    }

    // =============================================================================================
    // Deadlines (called by the scheduler, one transaction per item)
    // =============================================================================================

    /**
     * A step's deadline passed (F4, F9, F11, F14, F38): re-issue the same command, or act on the
     * exhausted budget: hand off before commit, open a case from commit on (uncertainty rule).
     */
    public void stepDeadline(UUID orderId, UUID sagaId, Step step) {
        Optional<OrderRow> order = repository.lockOrder(orderId);
        if (order.isEmpty()) {
            return;
        }
        Optional<SagaRow> active = loadActive(order.get());
        if (active.isEmpty() || !active.get().id().equals(sagaId) || active.get().status() != SagaStatus.RUNNING
                || !intentValid(order.get(), active.get())) {
            return;
        }
        SagaRow saga = active.get();
        Optional<StepRow> row = repository.step(sagaId, step);
        if (row.isEmpty() || row.get().status() != StepStatus.IN_FLIGHT
                || !repository.deadlinePassed(row.get().stepDeadlineAt())) {
            return;
        }
        if (step == Step.FENCE_INVENTORY || step == Step.FENCE_PAYMENT) {
            fenceOperation(step, "deadline_passed");
        }
        if (step.isCompensation()) {
            if (repository.deadlinePassed(saga.windowDeadlineAt())) {
                openCase(order.get(), saga, "RETRY_WINDOW_EXHAUSTED", "OPEN", null, null);
            } else {
                reissue(order.get(), saga, step);
            }
            return;
        }
        if (row.get().maxAttempts() == null || row.get().attempts() < row.get().maxAttempts()) {
            reissue(order.get(), saga, step);
            return;
        }
        switch (step) {
            case RESERVE_INVENTORY -> handoff(order.get(), saga, Trigger.RESERVE_ATTEMPTS_EXHAUSTED, null);
            case AUTHORIZE_PAYMENT -> handoff(order.get(), saga, Trigger.AUTHORIZE_ATTEMPTS_EXHAUSTED, null);
            // Fences are never bypassed, and commit/capture outcomes are never guessed: reconciliation
            // learns them (§6.2.5, F9, F11, F38).
            default -> openCase(order.get(), saga, "OUTCOME_UNRESOLVED", "OPEN", null, null);
        }
    }

    /** F5: the pre-commit deadline passed before {@code CommitInventory} was issued. */
    public void preCommitDeadline(UUID orderId) {
        Optional<OrderRow> order = repository.lockOrder(orderId);
        if (order.isEmpty()) {
            return;
        }
        Optional<SagaRow> active = loadActive(order.get());
        if (active.isEmpty() || active.get().type() != SagaType.PLACEMENT
                || active.get().status() != SagaStatus.RUNNING
                || active.get().currentStep() == Step.Stage.FENCE_PARTICIPANTS
                || !repository.deadlinePassed(active.get().windowDeadlineAt())
                || !CUSTOMER_CANCELLABLE.contains(order.get().status()) || !intentValid(order.get(), active.get())) {
            return;
        }
        handoff(order.get(), active.get(), Trigger.PRE_COMMIT_DEADLINE, null);
    }

    // =============================================================================================
    // Step mechanics
    // =============================================================================================

    private record Context(MessageEnvelope<?> envelope, OrderRow order, SagaRow saga, StepRow step) {
        UUID causationId() {
            return envelope.messageId();
        }
    }

    private void onReply(MessageEnvelope<?> envelope, UUID orderId, UUID sagaId, Long generation, String stepName,
                         Consumer<Context> action) {
        Optional<OrderRow> order = repository.lockOrder(orderId);
        if (order.isEmpty()) {
            observe(envelope, orderId, sagaId, generation, stepName, "UNKNOWN_ORDER");
            return;
        }
        if (repository.unresolvedCase(orderId).filter(c -> "INTENT_UNAVAILABLE".equals(c.reason())).isPresent()) {
            // §6.8.8 rule 1: a quarantined/unvalidated order applies no reply; it is only recorded.
            observe(envelope, orderId, sagaId, generation, stepName, "SUSPENDED_SAGA");
            return;
        }
        Optional<Step> step = parseStep(stepName);
        Optional<SagaRow> active;
        try {
            active = repository.activeSaga(orderId);
        } catch (IllegalArgumentException | NullPointerException unreadable) {
            failClosed(order.get(), "F34: saga row cannot be interpreted (" + unreadable.getMessage() + ")");
            observe(envelope, orderId, sagaId, generation, stepName, "SUSPENDED_SAGA");
            return;
        }
        if (step.isEmpty() || active.isEmpty() || !active.get().id().equals(sagaId)
                || (generation != null && active.get().generation() != generation)) {
            observe(envelope, orderId, sagaId, generation, stepName, "STALE_SAGA");
            return;
        }
        Optional<StepRow> row = repository.step(sagaId, step.get());
        if (row.isEmpty() || row.get().status() != StepStatus.IN_FLIGHT) {
            observe(envelope, orderId, sagaId, generation, stepName, "DUPLICATE");
            return;
        }
        if (active.get().status() == SagaStatus.SUSPENDED) {
            // An unresolved case owns the decision: outcomes of compensations already in flight are
            // recorded on their steps; everything else is an observation (F27).
            if (step.get().isCompensation()) {
                repository.completeStep(sagaId, step.get(), outcomeStatus(envelope), envelope.messageType(),
                        json.writeValueAsString(envelope.payload()));
            } else {
                observe(envelope, orderId, sagaId, generation, stepName, "SUSPENDED_SAGA");
            }
            return;
        }
        if (!intentValid(order.get(), active.get())) {
            observe(envelope, orderId, sagaId, generation, stepName, "SUSPENDED_SAGA");
            return;
        }
        action.accept(new Context(envelope, order.get(), active.get(), row.get()));
    }

    // =============================================================================================
    // Fail closed (F28, F34, §6.8.8)
    // =============================================================================================

    /** The active saga, or empty after failing closed when its row cannot be interpreted (F34). */
    private Optional<SagaRow> loadActive(OrderRow order) {
        try {
            return repository.activeSaga(order.id());
        } catch (IllegalArgumentException | NullPointerException unreadable) {
            failClosed(order, "F34: saga row cannot be interpreted (" + unreadable.getMessage() + ")");
            return Optional.empty();
        }
    }

    /** V2–V5 before deriving a command or applying a reply; an invalid intent fails closed (F28). */
    private boolean intentValid(OrderRow order, SagaRow saga) {
        SagaIntent predecessor = saga.predecessorId() == null ? null
                : repository.findSaga(saga.predecessorId()).map(SagaEngine::intent).orElse(null);
        Map<Step, StepStatus> steps = new EnumMap<>(Step.class);
        stepsOf(saga.id()).forEach((step, row) -> steps.put(step, row.status()));
        Optional<String> invalid = IntentValidation.validateIntent(intent(saga), predecessor, steps, order.status());
        invalid.ifPresent(reason -> failClosed(order, "F28: " + reason));
        return invalid.isEmpty();
    }

    public static SagaIntent intent(SagaRow saga) {
        return new SagaIntent(saga.id(), saga.type(), saga.trigger(), saga.type().targetOutcome(), saga.status(),
                saga.currentStep(), saga.predecessorId());
    }

    /**
     * §6.8.8 rule 2: no command, no step change, order unchanged; a {@code RUNNING} saga is suspended
     * by a status-only update and an {@code INTENT_UNAVAILABLE} case is opened for an operator.
     */
    public void failClosed(OrderRow order, String detail) {
        Optional<UUID> sagaId = repository.rawNonFinalSaga(order.id());
        sagaId.ifPresent(repository::suspendRaw);
        if (repository.unresolvedCase(order.id()).isEmpty()) {
            insertCase(order, sagaId.orElse(null), "INTENT_UNAVAILABLE", "AWAITING_OPERATOR",
                    json.writeValueAsString(Map.of("detail", detail)), null);
        }
        meters.counter("order_saga_fail_closed").increment();
    }

    private static StepStatus outcomeStatus(MessageEnvelope<?> envelope) {
        return switch (envelope.messageType()) {
            case "InventoryReleased", "InventoryRestocked", "PaymentVoided", "PaymentRefunded" -> StepStatus.SUCCEEDED;
            default -> StepStatus.FAILED;
        };
    }

    private void fenced(Context ctx, UUID controlOperationId, long acceptedGeneration) {
        if (!ctx.saga().id().equals(controlOperationId) || acceptedGeneration != ctx.saga().generation()) {
            fenceOperation(ctx.step().step(), "mismatch");
            conflict(ctx, "OrderFenced");
            return;
        }
        fenceOperation(ctx.step().step(), "accepted");
        // Fences are a saga's first steps: from the saga's start to this acknowledgement.
        Timer.builder("saga_fence_duration").tag("participant", participant(ctx.step().step()))
                .publishPercentileHistogram().register(meters)
                .record(elapsedSince(ctx.saga().startedAt()));
        succeed(ctx);
        Map<Step, StepRow> steps = stepsOf(ctx.saga().id());
        boolean bothFenced = steps.get(Step.FENCE_INVENTORY).status() == StepStatus.SUCCEEDED
                && steps.get(Step.FENCE_PAYMENT).status() == StepStatus.SUCCEEDED;
        if (!bothFenced) {
            return;
        }
        afterFences(ctx.order(), reload(ctx.saga()), ctx.causationId());
    }

    /**
     * Both fences of the saga's generation are acknowledged (by reply, or proven by reconciliation):
     * the placement continues to its first business step; a successor derives its steps (§6.2.5).
     */
    public void afterFences(OrderRow order, SagaRow saga, UUID causationId) {
        Map<Step, StepRow> steps = stepsOf(saga.id());
        if (saga.type() == SagaType.PLACEMENT) {
            // Handoffs wait until generation 1 is accepted by both participants (ADR-0007 §3).
            Optional<Trigger> requested = repository.handoffRequest(saga.id());
            if (requested.isPresent()) {
                handoff(order, saga, requested.get(), causationId);
            } else if (repository.deadlinePassed(saga.windowDeadlineAt())) {
                handoff(order, saga, Trigger.PRE_COMMIT_DEADLINE, causationId);
            } else {
                arm(order, saga, Step.RESERVE_INVENTORY, causationId);
            }
        } else if (saga.type() == SagaType.CANCELLATION && saga.trigger() != Trigger.INVARIANT_REPAIR
                && saga.trigger() != Trigger.OPERATOR_ASSIGNED) {
            startCompensation(order, saga, steps, causationId);
        } else {
            deriveFromSnapshots(order, saga, steps, causationId);
        }
    }

    /**
     * Refunds, repairs and operator-assigned successors (§6.8.6, §6.8.8, §6.9): the decision matrix of
     * the saga's type applied to the two authoritative post-fence snapshots. A participant state that
     * the matrix cannot reconcile opens a case; nothing is guessed.
     */
    private void deriveFromSnapshots(OrderRow order, SagaRow saga, Map<Step, StepRow> fences, UUID causationId) {
        String payment = snapshotStatus(fences.get(Step.FENCE_PAYMENT), "payment");
        String reservation = snapshotStatus(fences.get(Step.FENCE_INVENTORY), "reservation");
        boolean repair = order.status().isTerminal();
        ReconciliationMatrix.Decision decision = ReconciliationMatrix.fromSnapshots(saga.type(), repair,
                order.status(), payment, reservation);
        repository.setStage(saga, saga.type() == SagaType.REFUND ? Step.Stage.REFUND_AND_RESTOCK : Step.Stage.COMPENSATE);
        SagaRow staged = reload(saga);
        Step paymentStep = saga.type() == SagaType.REFUND ? Step.REFUND_PAYMENT : Step.VOID_PAYMENT;
        Step inventoryStep = saga.type() == SagaType.REFUND ? Step.RESTOCK_INVENTORY : Step.RELEASE_INVENTORY;
        switch (decision.kind()) {
            case COMPLETE -> {
                repository.insertStep(saga.id(), paymentStep, StepStatus.NOT_REQUIRED, null, operationKey(saga, paymentStep));
                repository.insertStep(saga.id(), inventoryStep, StepStatus.NOT_REQUIRED, null,
                        operationKey(saga, inventoryStep));
                completeSaga(order, staged, decision.outcome(), causationId);
            }
            case RESUME, AWAIT_OPERATOR -> {
                List<Step> commands = decision.commands();
                boolean paymentCommand = commands.stream().anyMatch(s -> s.participant() == Step.Participant.PAYMENT);
                boolean inventoryCommand = commands.stream().anyMatch(s -> s.participant() == Step.Participant.INVENTORY);
                if (decision.kind() == ReconciliationMatrix.Kind.AWAIT_OPERATOR) {
                    repository.insertObservedStep(saga.id(), Step.REFUND_PAYMENT, StepStatus.FAILED,
                            UuidV7.generate(clock).toString(), "OBSERVED:REFUND_FAILED");
                } else if (!paymentCommand) {
                    repository.insertStep(saga.id(), paymentStep, StepStatus.NOT_REQUIRED, null,
                            operationKey(saga, paymentStep));
                }
                if (!inventoryCommand) {
                    repository.insertStep(saga.id(), inventoryStep, StepStatus.NOT_REQUIRED, null,
                            operationKey(saga, inventoryStep));
                }
                for (Step command : commands) {
                    repository.insertStep(saga.id(), command, StepStatus.PENDING, null, command == Step.REFUND_PAYMENT
                            ? UuidV7.generate(clock).toString() : operationKey(saga, command));
                    issue(order, staged, command, causationId);
                }
                if (decision.kind() == ReconciliationMatrix.Kind.AWAIT_OPERATOR) {
                    openCase(order, reload(staged), "REFUND_FAILED", "AWAITING_OPERATOR",
                            json.writeValueAsString(Map.of("cell", decision.cell())), causationId);
                }
            }
            default -> openCase(order, staged, "INTENT_CONFLICT", "AWAITING_OPERATOR",
                    json.writeValueAsString(Map.of("cell", decision.cell(), "payment", String.valueOf(payment),
                            "reservation", String.valueOf(reservation))), causationId);
        }
    }

    /** §6.2.5 derivation from the predecessor's steps and both fence snapshots. */
    private void startCompensation(OrderRow order, SagaRow saga, Map<Step, StepRow> fenceSteps, UUID causationId) {
        Map<Step, StepRow> predecessor = stepsOf(saga.predecessorId());
        Map<Step, StepStatus> statuses = new EnumMap<>(Step.class);
        predecessor.forEach((step, row) -> statuses.put(step, row.status()));
        StepRow authorize = predecessor.get(Step.AUTHORIZE_PAYMENT);
        CompensationPlan plan = CompensationPlan.derive(statuses, authorize != null && authorize.attempts() > 0,
                snapshotStatus(fenceSteps.get(Step.FENCE_INVENTORY), "reservation"),
                snapshotStatus(fenceSteps.get(Step.FENCE_PAYMENT), "payment"));
        repository.setStage(saga, Step.Stage.COMPENSATE);
        SagaRow compensating = reload(saga);
        repository.insertStep(saga.id(), plan.inventory(), StepStatus.PENDING, null, operationKey(saga, plan.inventory()));
        issue(order, compensating, plan.inventory(), causationId);
        compensation(saga, plan.inventory());
        if (plan.payment() == null) {
            repository.insertStep(saga.id(), Step.VOID_PAYMENT, StepStatus.NOT_REQUIRED, null,
                    operationKey(saga, Step.VOID_PAYMENT));
        } else {
            String key = plan.payment() == Step.REFUND_PAYMENT ? UuidV7.generate(clock).toString()
                    : operationKey(saga, plan.payment());
            repository.insertStep(saga.id(), plan.payment(), StepStatus.PENDING, null, key);
            issue(order, compensating, plan.payment(), causationId);
            compensation(saga, plan.payment());
        }
    }

    private void compensated(Context ctx) {
        succeed(ctx);
        completeIfDone(ctx.order(), reload(ctx.saga()), ctx.causationId());
    }

    /**
     * Completion rules K2 and K3 (§6.8.4), applied in the transaction that records the deciding reply:
     * every compensation step {@code SUCCEEDED} or {@code NOT_REQUIRED} (a void rejected because funds
     * were captured counts once the refund succeeded; a step reconciliation superseded counts as done).
     */
    public boolean completeIfDone(OrderRow order, SagaRow saga, UUID causationId) {
        if (saga.status() != SagaStatus.RUNNING || saga.type() == SagaType.PLACEMENT) {
            return false;
        }
        Map<Step, StepRow> steps = stepsOf(saga.id());
        boolean refunded = steps.containsKey(Step.REFUND_PAYMENT)
                && steps.get(Step.REFUND_PAYMENT).status() == StepStatus.SUCCEEDED;
        List<StepRow> business = steps.values().stream().filter(s -> s.step().isCompensation()).toList();
        boolean done = !business.isEmpty() && business.stream().allMatch(s -> s.status() == StepStatus.SUCCEEDED
                || s.status() == StepStatus.NOT_REQUIRED || superseded(s)
                || (s.step() == Step.VOID_PAYMENT && s.status() == StepStatus.FAILED && refunded));
        if (done) {
            completeSaga(order, saga, saga.type() == SagaType.REFUND ? OrderStatus.REFUNDED : OrderStatus.CANCELLED,
                    causationId);
        }
        return done;
    }

    private static boolean superseded(StepRow step) {
        return step.status() == StepStatus.FAILED && step.outcome() != null
                && step.outcome().startsWith(SagaRepository.SUPERSEDED);
    }

    /** Moves the order within the placement and arms the next forward step. */
    private void advance(Context ctx, OrderStatus target, Step next) {
        OrderStatus status = ctx.order().status().transitionTo(target, SagaType.PLACEMENT);
        repository.setOrderStatus(ctx.order().id(), ctx.order().status(), status);
        arm(reload(ctx.order()), reload(ctx.saga()), next, ctx.causationId());
    }

    public void arm(OrderRow order, SagaRow saga, Step step, UUID causationId) {
        repository.setStage(saga, step.stage());
        repository.insertStep(saga.id(), step, StepStatus.PENDING, timings.maxStepAttempts(), operationKey(saga, step));
        issue(order, reload(saga), step, causationId);
    }

    public void startFences(OrderRow order, SagaRow saga, UUID causationId) {
        for (Step.Participant participant : Step.Participant.values()) {
            Step fence = Step.fence(participant);
            repository.insertStep(saga.id(), fence, StepStatus.PENDING, timings.maxStepAttempts(),
                    saga.id().toString());
            issue(order, saga, fence, causationId);
        }
    }

    private void reissue(OrderRow order, SagaRow saga, Step step) {
        issue(order, saga, step, null);
        meters.counter("saga_step_reissues", "step", step.name()).increment();
    }

    /** Writes the step's command to the outbox and marks it issued with a database-time deadline. */
    public void issue(OrderRow order, SagaRow saga, Step step, UUID causationId) {
        StepRow row = repository.step(saga.id(), step).orElseThrow();
        UUID commandId = append(order, saga, step, row.operationKey(), causationId);
        Duration deadline = step.isCompensation()
                ? timings.compensationBackoff(row.attempts() + 1, ThreadLocalRandom.current().nextDouble())
                : timings.stepTimeout();
        repository.markIssued(saga.id(), step, commandId, deadline);
    }

    private UUID append(OrderRow order, SagaRow saga, Step step, String key, UUID causationId) {
        UUID orderId = order.id();
        UUID sagaId = saga.id();
        long generation = saga.generation();
        String aggregate = orderId.toString();
        return switch (step) {
            case FENCE_INVENTORY -> outbox.append(InventoryContracts.FENCE_ORDER, AGGREGATE, aggregate,
                    new InventoryMessages.FenceOrder(orderId, generation - 1, generation, sagaId, sagaId, null,
                            step.name()), orderId, causationId);
            case FENCE_PAYMENT -> outbox.append(PaymentContracts.FENCE_ORDER, AGGREGATE, aggregate,
                    new PaymentMessages.FenceOrder(orderId, generation - 1, generation, sagaId, sagaId, null,
                            step.name()), orderId, causationId);
            case RESERVE_INVENTORY -> outbox.append(InventoryContracts.RESERVE, AGGREGATE, aggregate,
                    new InventoryMessages.ReserveInventory(orderId, sagaId, step.name(), generation, key,
                            repository.lines(orderId).stream().map(l -> new InventoryMessages.Line(l.sku(),
                                    l.quantity())).toList(), saga.leaseExpiresAt()), orderId, causationId);
            case AUTHORIZE_PAYMENT -> outbox.append(PaymentContracts.AUTHORIZE, AGGREGATE, aggregate,
                    new PaymentMessages.AuthorizePayment(orderId, sagaId, step.name(), generation, key,
                            order.customerId(), order.totalAmount(), order.currency()), orderId, causationId);
            case COMMIT_INVENTORY -> outbox.append(InventoryContracts.COMMIT, AGGREGATE, aggregate,
                    new InventoryMessages.CommitInventory(orderId, sagaId, step.name(), generation, key), orderId,
                    causationId);
            case CAPTURE_PAYMENT -> outbox.append(PaymentContracts.CAPTURE, AGGREGATE, aggregate,
                    new PaymentMessages.CapturePayment(orderId, sagaId, step.name(), generation, key), orderId,
                    causationId);
            case RELEASE_INVENTORY -> outbox.append(InventoryContracts.RELEASE, AGGREGATE, aggregate,
                    new InventoryMessages.ReleaseInventory(orderId, sagaId, step.name(), generation, key), orderId,
                    causationId);
            case RESTOCK_INVENTORY -> outbox.append(InventoryContracts.RESTOCK, AGGREGATE, aggregate,
                    new InventoryMessages.RestockInventory(orderId, sagaId, step.name(), generation, key), orderId,
                    causationId);
            case VOID_PAYMENT -> outbox.append(PaymentContracts.VOID, AGGREGATE, aggregate,
                    new PaymentMessages.VoidPayment(orderId, sagaId, step.name(), generation, key), orderId,
                    causationId);
            case REFUND_PAYMENT -> outbox.append(PaymentContracts.REFUND, AGGREGATE, aggregate,
                    new PaymentMessages.RefundPayment(orderId, sagaId, step.name(), generation, key,
                            order.totalAmount(), order.currency(), UUID.fromString(key)), orderId, causationId);
        };
    }

    private void succeed(Context ctx) {
        repository.completeStep(ctx.saga().id(), ctx.step().step(), StepStatus.SUCCEEDED,
                ctx.envelope().messageType(), json.writeValueAsString(ctx.envelope().payload()));
    }

    private void fail(Context ctx) {
        repository.completeStep(ctx.saga().id(), ctx.step().step(), StepStatus.FAILED,
                ctx.envelope().messageType(), json.writeValueAsString(ctx.envelope().payload()));
    }

    private void complete(Context ctx, OrderStatus finalState, String outcome,
                          com.dcp.events.MessageContract<OrderOutcome> event, String reason) {
        completeSaga(reload(ctx.order()), reload(ctx.saga()), finalState, reason, ctx.causationId());
    }

    public void completeSaga(OrderRow order, SagaRow saga, OrderStatus finalState, UUID causationId) {
        completeSaga(order, saga, finalState, saga.trigger().name(), causationId);
    }

    /**
     * {@code RUNNING/SUSPENDED → COMPLETED} with the order's final state (a transition only the owning
     * saga can make) and its outcome event. A repair leaves the already-final order unchanged and
     * emits no event (K2, K3).
     */
    private void completeSaga(OrderRow order, SagaRow saga, OrderStatus finalState, String reason, UUID causationId) {
        boolean repair = order.status() == finalState;
        if (!repair) {
            OrderStatus status = order.status().transitionTo(finalState, saga.type());
            repository.setOrderStatus(order.id(), order.status(), status);
        }
        repository.setSagaStatus(saga, SagaStatus.COMPLETED, finalState.name(), Step.Stage.DONE);
        if (!repair) {
            OrderRow done = reload(order);
            outbox.append(outcomeEvent(finalState), OrderEvents.AGGREGATE_TYPE, done.id().toString(),
                    new OrderOutcome(done.id(), done.customerId(), done.status().name(), done.totalAmount(),
                            done.currency(), reason, done.sagaGeneration()), done.id(), causationId);
        }
        if (!repair) {
            meters.counter("orders_completed", "status", finalState.name(), "saga_type", saga.type().name())
                    .increment();
        }
        Timer.builder("saga_duration").tag("saga_type", saga.type().name()).tag("outcome", finalState.name())
                .publishPercentileHistogram().register(meters).record(elapsedSince(saga.startedAt()));
    }

    // ---- metrics (PROJECT_SPEC.md §10) ----------------------------------------------------------

    private void fenceOperation(Step step, String outcome) {
        meters.counter("saga_fence_operations", "participant", participant(step), "outcome", outcome).increment();
    }

    private void compensation(SagaRow saga, Step step) {
        meters.counter("saga_compensations", "reason", saga.trigger().name(), "step", step.name()).increment();
    }

    private static String participant(Step step) {
        return step == Step.FENCE_PAYMENT ? "payment" : "inventory";
    }

    private Duration elapsedSince(Instant start) {
        Duration elapsed = start == null ? Duration.ZERO : Duration.between(start, clock.instant());
        return elapsed.isNegative() ? Duration.ZERO : elapsed;
    }

    private static com.dcp.events.MessageContract<OrderOutcome> outcomeEvent(OrderStatus finalState) {
        return switch (finalState) {
            case CONFIRMED -> OrderEvents.ORDER_CONFIRMED;
            case REJECTED -> OrderEvents.ORDER_REJECTED;
            case CANCELLED -> OrderEvents.ORDER_CANCELLED;
            case REFUNDED -> OrderEvents.ORDER_REFUNDED;
            default -> throw new IllegalArgumentException(finalState + " is not a final outcome");
        };
    }

    private void conflict(Context ctx, String what) {
        fail(ctx);
        openCase(ctx.order(), reload(ctx.saga()), "INTENT_CONFLICT", "AWAITING_OPERATOR", observation(ctx),
                ctx.causationId());
        meters.counter("order_saga_intent_conflicts", "message", what).increment();
    }

    /**
     * Case opening (§6.2.4, §6.8.1): saga {@code SUSPENDED}, case inserted, operator event emitted;
     * the order keeps its state. At most one unresolved case per order (I8).
     */
    public void openCase(OrderRow order, SagaRow saga, String reason, String status, String observationJson,
                         UUID causationId) {
        if (repository.unresolvedCase(order.id()).isPresent()) {
            return;
        }
        if (saga.status() == SagaStatus.RUNNING) {
            repository.setSagaStatus(saga, SagaStatus.SUSPENDED, null, saga.currentStep());
        }
        insertCase(order, saga.id(), reason, status, observationJson, causationId);
    }

    /**
     * Inserts a case with its audit event and operator notification. F30 loop protection: an order
     * that already opened {@code max-cases-per-order} cases within 24 h goes to an operator.
     */
    public UUID insertCase(OrderRow order, UUID sagaId, String reason, String status, String observationJson,
                           UUID causationId) {
        if ("OPEN".equals(status) && repository.casesOpenedWithin24h(order.id()) >= budget.maxCasesPerOrder()) {
            reason = "AUTO_RESOLUTION_EXHAUSTED";
            status = "AWAITING_OPERATOR";
        }
        UUID caseId = UuidV7.generate(clock);
        repository.insertCase(caseId, order.id(), sagaId, reason, status, observationJson);
        repository.insertCaseEvent(UuidV7.generate(clock), caseId, "OPENED", ACTOR,
                json.writeValueAsString(Map.of("reason", reason, "status", status)));
        outbox.append(OrderEvents.ORDER_RECONCILIATION_REQUIRED, OrderEvents.AGGREGATE_TYPE, order.id().toString(),
                new ReconciliationRequired(order.id(), caseId, sagaId, reason, status, order.status().name()),
                order.id(), causationId);
        String sagaType = sagaId == null ? "NONE"
                : repository.findSaga(sagaId).map(s -> s.type().name()).orElse("NONE");
        meters.counter("reconciliation_cases_opened", "reason", reason, "saga_type", sagaType).increment();
        return caseId;
    }

    private String observation(Context ctx) {
        return json.writeValueAsString(Map.of("messageType", ctx.envelope().messageType(),
                "messageId", ctx.envelope().messageId().toString(), "payload", ctx.envelope().payload()));
    }

    private void observe(MessageEnvelope<?> envelope, UUID orderId, UUID sagaId, Long generation, String step,
                         String disposition) {
        repository.insertObservation(UuidV7.generate(clock), orderId, envelope.messageId(), envelope.messageType(),
                sagaId, generation, step, disposition, json.writeValueAsString(envelope.payload()));
        meters.counter("order_saga_observations", "disposition", disposition).increment();
    }

    public Map<Step, StepRow> stepsOf(UUID sagaId) {
        Map<Step, StepRow> steps = new EnumMap<>(Step.class);
        if (sagaId != null) {
            for (StepRow row : repository.steps(sagaId)) {
                steps.put(row.step(), row);
            }
        }
        return steps;
    }

    private String snapshotStatus(StepRow fence, String aggregate) {
        if (fence == null || fence.replyPayload() == null) {
            return null;
        }
        JsonNode status = json.readTree(fence.replyPayload()).path("snapshot").path(aggregate).path("status");
        return status.isString() ? status.asString() : null;
    }

    public static String operationKey(SagaRow saga, Step step) {
        return saga.id() + ":" + step.name();
    }

    private static Optional<Step> parseStep(String name) {
        if (name == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(Step.valueOf(name));
        } catch (IllegalArgumentException unknown) {
            return Optional.empty();
        }
    }

    private OrderRow reload(OrderRow order) {
        return repository.findOrder(order.id()).orElseThrow();
    }

    private SagaRow reload(SagaRow saga) {
        return repository.findSaga(saga.id()).orElseThrow();
    }

    /** Visible for the API: the steps of a saga, for status views. */
    public List<StepRow> steps(UUID sagaId) {
        return repository.steps(sagaId);
    }
}
