package com.dcp.order.reconcile;

import com.dcp.events.inventory.InventoryContracts;
import com.dcp.events.inventory.InventoryMessages;
import com.dcp.events.payment.PaymentContracts;
import com.dcp.events.payment.PaymentMessages;
import com.dcp.messaging.outbox.OutboxWriter;
import com.dcp.order.domain.IntentValidation;
import com.dcp.order.domain.IntentValidation.SagaIntent;
import com.dcp.order.domain.Invariants;
import com.dcp.order.domain.OrderStatus;
import com.dcp.order.domain.ParticipantView;
import com.dcp.order.domain.ReconciliationBudget;
import com.dcp.order.domain.ReconciliationMatrix;
import com.dcp.order.domain.ReconciliationMatrix.Decision;
import com.dcp.order.domain.ReconciliationMatrix.Facts;
import com.dcp.order.domain.SagaStatus;
import com.dcp.order.domain.SagaTimings;
import com.dcp.order.domain.SagaType;
import com.dcp.order.domain.Step;
import com.dcp.order.domain.StepReceipts;
import com.dcp.order.domain.StepStatus;
import com.dcp.order.domain.Trigger;
import com.dcp.order.reconcile.CaseRepository.CaseRecord;
import com.dcp.order.reconcile.ParticipantClient.Observation;
import com.dcp.order.reconcile.ParticipantClient.ParticipantUnreachable;
import com.dcp.order.saga.SagaEngine;
import com.dcp.order.saga.SagaRepository;
import com.dcp.order.saga.SagaRepository.LineRow;
import com.dcp.order.saga.SagaRepository.OrderRow;
import com.dcp.order.saga.SagaRepository.SagaRow;
import com.dcp.order.saga.SagaRepository.StepRow;
import com.dcp.web.id.UuidV7;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Reconciliation (PROJECT_SPEC.md §6.8): the job and every operator action use the same path —
 * claim (short transaction), validate intent, observe the participants (no transaction), then one
 * apply transaction that locks the order first, re-checks the versions the claim saw, and records
 * reconstructed step outcomes, the owning saga's order transition, the next commands and the case
 * resolution atomically (§6.8.2). A run that loses its claim or sees a concurrent change applies
 * nothing (F25, F26).
 */
@Service
public class ReconciliationService {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationService.class);
    public static final String JOB = "reconciliation-job";

    private final SagaRepository sagas;
    private final CaseRepository cases;
    private final SagaEngine engine;
    private final ParticipantClient participants;
    private final TransactionTemplate transactions;
    private final SagaTimings timings;
    private final ReconciliationBudget budget;
    private final OutboxWriter outbox;
    private final JsonMapper json;
    private final Clock clock;
    private final MeterRegistry meters;

    public ReconciliationService(SagaRepository sagas, CaseRepository cases, SagaEngine engine,
                                 ParticipantClient participants, TransactionTemplate transactions, SagaTimings timings,
                                 ReconciliationBudget budget, OutboxWriter outbox, JsonMapper json, Clock clock,
                                 MeterRegistry meters) {
        this.sagas = sagas;
        this.cases = cases;
        this.engine = engine;
        this.participants = participants;
        this.transactions = transactions;
        this.timings = timings;
        this.budget = budget;
        this.outbox = outbox;
        this.json = json;
        this.clock = clock;
        this.meters = meters;
    }

    /** What a run did, for the job's log and the operator's response. */
    public record Result(String outcome, String cell, String detail) {

        public static Result of(String outcome, String cell, String detail) {
            return new Result(outcome, cell, detail);
        }

        public boolean claimLost() {
            return "NOT_CLAIMED".equals(outcome);
        }
    }

    /**
     * Records an operator action's response (§6.8.5) in the same transaction that applies the
     * action's effects, so an action never takes effect without its audit and idempotency record. A
     * lost claim changed nothing and is not recorded (the operator may retry with the same key).
     */
    @FunctionalInterface
    public interface Audit {

        Audit NONE = result -> {
        };

        void record(Result result);
    }

    private static Result done(Audit audit, Result result) {
        if (!result.claimLost()) {
            audit.record(result);
        }
        return result;
    }

    /** Runs {@code work} in one transaction and records its result there. */
    private Result inTransaction(Audit audit, java.util.function.Supplier<Result> work) {
        return transactions.execute(s -> done(audit, work.get()));
    }

    private Result rejected(Audit audit, String detail) {
        return inTransaction(audit, () -> Result.of("REJECTED", null, detail));
    }

    // =============================================================================================
    // The job (§6.8.2 step 7: automatic runs never claim AWAITING_OPERATOR cases)
    // =============================================================================================

    public int runDue(int limit) {
        int handled = 0;
        for (UUID caseId : cases.due(limit)) {
            try {
                Result result = run(caseId, JOB, false);
                handled += result.claimLost() ? 0 : 1;
            } catch (RuntimeException e) {
                // A concurrent change aborted the apply transaction: the claim expires and the next
                // run re-observes (F25).
                log.warn("Reconciliation of case {} not applied: {}", caseId, e.toString());
            }
        }
        return handled;
    }

    /** One claim → validate → observe → apply run (§6.8.2). */
    public Result run(UUID caseId, String actor, boolean operator) {
        return run(caseId, actor, operator, Audit.NONE);
    }

    private Result run(UUID caseId, String actor, boolean operator, Audit audit) {
        Optional<Long> claimed = transactions.execute(s -> cases.claim(caseId, actor, timings.claimTtl(), operator));
        if (claimed.isEmpty()) {
            return Result.of("NOT_CLAIMED", null, "Another run owns the case");
        }
        long version = claimed.get();
        CaseRecord c = cases.find(caseId).orElseThrow();
        if (c.closing()) {
            return verifyClose(c, version, actor, operator, audit);
        }
        if (c.sagaId() == null || "INVARIANT_VIOLATION".equals(c.reason())) {
            return inTransaction(audit, () -> {
                cases.awaitOperator(caseId, version, c.reason(), null);
                return Result.of("AWAITING_OPERATOR", null, "No saga to resume; an operator must CLOSE or assign "
                        + "intent");
            });
        }
        Optional<Snapshot> snapshot = validate(c, version, actor, audit);
        if (snapshot.isEmpty()) {
            return INTENT_UNAVAILABLE;
        }
        Observation observation;
        try {
            observation = participants.observe(c.orderId());
        } catch (ParticipantUnreachable unreachable) {
            return unreachable(c, version, operator, unreachable, audit);
        }
        Result result = inTransaction(audit, () -> apply(c, version, snapshot.get(), observation, actor));
        meters.counter("order_reconciliation_runs", "outcome", result.outcome()).increment();
        return result;
    }

    private static final Result INTENT_UNAVAILABLE = Result.of("AWAITING_OPERATOR", "C1", "Intent unavailable");

    /** What the claim saw: versions the apply transaction re-checks. */
    private record Snapshot(long orderVersion, long sagaVersion) {
    }

    /** §6.8.3 (C1): intent invalid → {@code AWAITING_OPERATOR} ({@code INTENT_UNAVAILABLE}). */
    private Optional<Snapshot> validate(CaseRecord c, long version, String actor, Audit audit) {
        return transactions.execute(s -> {
            OrderRow order = sagas.findOrder(c.orderId()).orElseThrow();
            Optional<String> invalid;
            long sagaVersion = -1;
            try {
                List<SagaRow> all = sagas.sagasOf(c.orderId());
                Map<UUID, SagaRow> byId = all.stream().collect(Collectors.toMap(SagaRow::id, Function.identity()));
                SagaRow saga = byId.get(c.sagaId());
                List<SagaIntent> active = all.stream().filter(r -> r.status().isActive()).map(SagaEngine::intent)
                        .toList();
                SagaIntent predecessor = saga == null || saga.predecessorId() == null ? null
                        : Optional.ofNullable(byId.get(saga.predecessorId())).map(SagaEngine::intent).orElse(null);
                Map<Step, StepStatus> steps = new EnumMap<>(Step.class);
                if (saga != null) {
                    engine.stepsOf(saga.id()).forEach((step, row) -> steps.put(step, row.status()));
                    sagaVersion = saga.version();
                }
                invalid = IntentValidation.validate(c.sagaId(), active, saga == null ? null : SagaEngine.intent(saga),
                        predecessor, steps, order.status());
            } catch (IllegalArgumentException | NullPointerException unreadable) {
                invalid = Optional.of("F34: saga row cannot be interpreted");
            }
            if (invalid.isPresent()) {
                cases.awaitOperator(c.id(), version, "INTENT_UNAVAILABLE", observationJson(Map.of("detail",
                        invalid.get())));
                event(c.id(), "INTENT_UNAVAILABLE", actor, Map.of("detail", invalid.get()));
                meters.counter("order_reconciliation_runs", "outcome", "INTENT_UNAVAILABLE").increment();
                audit.record(INTENT_UNAVAILABLE);
                return Optional.<Snapshot>empty();
            }
            return Optional.of(new Snapshot(order.version(), sagaVersion));
        });
    }

    /** C2: case back to {@code OPEN} with backoff, or to an operator once the budget is spent (F30). */
    private Result unreachable(CaseRecord c, long version, boolean operator, ParticipantUnreachable e,
                               Audit audit) {
        String detail = e.getMessage();
        Result result = Result.of("PARTICIPANT_UNREACHABLE", "C2", detail);
        transactions.executeWithoutResult(s -> {
            String observation = observationJson(Map.of("unreachable", detail));
            if (operator) {
                cases.awaitOperator(c.id(), version, c.reason(), observation);
            } else if (c.autoAttempts() + 1 >= budget.maxAutoAttempts()) {
                cases.awaitOperator(c.id(), version, "AUTO_RESOLUTION_EXHAUSTED", observation);
                event(c.id(), "AUTO_RESOLUTION_EXHAUSTED", JOB, Map.of("attempts", c.autoAttempts() + 1));
            } else {
                cases.reopen(c.id(), version, budget.backoff(c.autoAttempts() + 1), observation);
            }
            audit.record(result);
        });
        meters.counter("order_reconciliation_runs", "outcome", "UNREACHABLE").increment();
        return result;
    }

    // =============================================================================================
    // Apply (§6.8.2 steps 4–6, one transaction)
    // =============================================================================================

    private Result apply(CaseRecord c, long version, Snapshot snapshot, Observation observation, String actor) {
        OrderRow order = sagas.lockOrder(c.orderId()).orElseThrow();
        CaseRecord current = cases.lock(c.id()).orElseThrow();
        if (!cases.holds(current, version)) {
            return Result.of("NOT_CLAIMED", null, "The claim was taken over");
        }
        SagaRow saga = sagas.findSaga(c.sagaId()).orElseThrow();
        String observed = observationJson(observation);
        if (order.version() != snapshot.orderVersion() || saga.version() != snapshot.sagaVersion()) {
            cases.reopen(c.id(), version, budget.backoff(1), observed);
            return Result.of("REOPENED", null, "Order or saga changed since the claim");
        }
        long generation = saga.generation();
        long inventoryGeneration = observation.inventory().acceptedGeneration();
        long paymentGeneration = observation.payment().acceptedGeneration();
        Map<Step, StepRow> steps = engine.stepsOf(saga.id());

        // C0: both participants at the saga's generation before any matrix cell.
        if (inventoryGeneration != generation || paymentGeneration != generation) {
            return generationPrecheck(c, version, order, saga, steps, observation, observed, actor);
        }
        if (saga.currentStep() == Step.Stage.FENCE_PARTICIPANTS) {
            return proveFences(c, version, order, saga, steps, observation, observed, actor);
        }

        // §6.8.3.1: propose outcomes of in-flight steps from exact receipts only.
        Map<Step, ParticipantView.Receipt> proofs = new EnumMap<>(Step.class);
        Map<Step, StepStatus> proposed = new EnumMap<>(Step.class);
        for (StepRow row : steps.values()) {
            proposed.put(row.step(), row.status());
            if (row.step().stage() == Step.Stage.FENCE_PARTICIPANTS || row.status() != StepStatus.IN_FLIGHT) {
                continue;
            }
            ParticipantView view = observation.of(row.step().participant());
            view.receiptFor(generation, saga.id(), row.step(), row.operationKey())
                    .ifPresent(receipt -> StepReceipts.proven(row.step(), receipt, view.status()).ifPresent(status -> {
                        proofs.put(row.step(), receipt);
                        proposed.put(row.step(), status);
                    }));
        }
        boolean placement = saga.type() == SagaType.PLACEMENT;
        Facts facts = new Facts(saga.type(), order.status().isTerminal(), order.status(), proposed,
                sagas.everIssued(order.id()), observation.payment().status(), observation.inventory().status(),
                placement && sagas.deadlinePassed(saga.windowDeadlineAt()),
                placement && timings.leaseSufficientForCommit(saga.leaseExpiresAt(), sagas.now()),
                captureMatchesOrder(order, observation), sagas.sagasOf(order.id()).size() > 1);
        Decision decision = ReconciliationMatrix.decide(facts);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("cell", decision.cell());
        detail.put("payment", String.valueOf(facts.payment()));
        detail.put("reservation", String.valueOf(facts.reservation()));
        detail.put("reconstructed", proofs.keySet().stream().map(Enum::name).toList());

        switch (decision.kind()) {
            case CONFLICT -> {
                cases.awaitOperator(c.id(), version, "INTENT_CONFLICT", observed);
                event(c.id(), "CONFLICT", actor, detail);
                return Result.of("AWAITING_OPERATOR", decision.cell(), "INTENT_CONFLICT");
            }
            case COMPLETE -> {
                persist(saga, proofs, proposed);
                supersedeOpenSteps(saga, decision.cell(), List.of());
                cases.resolve(c.id(), version, "COMPLETE", actor, null, observed);
                event(c.id(), "RESOLVED_COMPLETE", actor, detail);
                OrderRow advanced = placement ? advancePlacement(order, previousOf(decision.outcome(), order)) : order;
                engine.completeSaga(advanced, reload(saga), decision.outcome(), null);
                return Result.of("RESOLVED_COMPLETE", decision.cell(), decision.outcome().name());
            }
            case HANDOFF -> {
                persist(saga, proofs, proposed);
                cases.resolve(c.id(), version, "HANDOFF", actor, null, observed);
                event(c.id(), "RESOLVED_HANDOFF", actor, detail);
                engine.handoff(sagas.findOrder(order.id()).orElseThrow(), reload(saga),
                        Trigger.RECONCILIATION_DECISION, null);
                return Result.of("RESOLVED_HANDOFF", decision.cell(), null);
            }
            case AWAIT_OPERATOR -> {
                persist(saga, proofs, proposed);
                if (sagas.step(saga.id(), Step.REFUND_PAYMENT).isEmpty()) {
                    sagas.insertObservedStep(saga.id(), Step.REFUND_PAYMENT, StepStatus.FAILED,
                            UuidV7.generate(clock).toString(), "OBSERVED:REFUND_FAILED");
                }
                // "+ operator" cells: compensations independent of the pending decision are issued
                // while the saga stays suspended; their replies are recorded on the steps.
                issueCommands(order, reload(saga), decision.commands(), decision.cell());
                cases.awaitOperator(c.id(), version, "REFUND_FAILED", observed);
                event(c.id(), "AWAITING_OPERATOR", actor, detail);
                return Result.of("AWAITING_OPERATOR", decision.cell(), "REFUND_FAILED");
            }
            default -> {
                persist(saga, proofs, proposed);
                cases.resolve(c.id(), version, "RESUME", actor, null, observed);
                event(c.id(), "RESOLVED_RESUME", actor, detail);
                resume(order, reload(saga), decision);
                return Result.of("RESOLVED_RESUME", decision.cell(), decision.commands().toString());
            }
        }
    }

    /**
     * C0 (§6.8.4): a participant exactly at the predecessor generation whose fence is still open gets
     * only its {@code FenceOrder} again and the saga waits for the acknowledgement; any other
     * generation is {@code INTENT_CONFLICT} (F39).
     */
    private Result generationPrecheck(CaseRecord c, long version, OrderRow order, SagaRow saga,
                                      Map<Step, StepRow> steps, Observation observation, String observed,
                                      String actor) {
        long generation = saga.generation();
        boolean onlyPredecessor = true;
        List<Step> reissue = new java.util.ArrayList<>();
        for (Step.Participant participant : Step.Participant.values()) {
            long accepted = observation.of(participant).acceptedGeneration();
            if (accepted == generation) {
                continue;
            }
            StepRow fence = steps.get(Step.fence(participant));
            if (accepted != generation - 1 || fence == null || fence.status() == StepStatus.SUCCEEDED
                    || fence.status() == StepStatus.FAILED) {
                onlyPredecessor = false;
            } else {
                reissue.add(fence.step());
            }
        }
        Map<String, Object> detail = Map.of("cell", "C0", "generation", generation, "inventory",
                observation.inventory().acceptedGeneration(), "payment", observation.payment().acceptedGeneration());
        if (!onlyPredecessor) {
            cases.awaitOperator(c.id(), version, "INTENT_CONFLICT", observed);
            event(c.id(), "CONFLICT", actor, detail);
            return Result.of("AWAITING_OPERATOR", "C0", "Participant generation conflict");
        }
        cases.resolve(c.id(), version, "RESUME", actor, null, observed);
        event(c.id(), "RESOLVED_RESUME", actor, detail);
        sagas.setSagaStatus(saga, SagaStatus.RUNNING, null, saga.currentStep());
        SagaRow running = reload(saga);
        for (Step fence : reissue) {
            engine.issue(order, running, fence, null);
        }
        return Result.of("RESOLVED_RESUME", "C0", "FenceOrder re-issued: " + reissue);
    }

    /**
     * F38: both participants accepted this saga's generation but an acknowledgement was lost. The
     * snapshot proves the fence only when its last control operation is this saga's; then the saga
     * continues exactly as if both replies had arrived.
     */
    private Result proveFences(CaseRecord c, long version, OrderRow order, SagaRow saga, Map<Step, StepRow> steps,
                               Observation observation, String observed, String actor) {
        for (Step.Participant participant : Step.Participant.values()) {
            StepRow fence = steps.get(Step.fence(participant));
            if (fence != null && fence.status() == StepStatus.SUCCEEDED) {
                continue;
            }
            if (fence == null || fence.status() == StepStatus.FAILED
                    || !saga.id().equals(observation.of(participant).lastControlOperationId())) {
                cases.awaitOperator(c.id(), version, "INTENT_CONFLICT", observed);
                event(c.id(), "CONFLICT", actor, Map.of("cell", "C0", "detail", "foreign fence at " + participant));
                return Result.of("AWAITING_OPERATOR", "C0", "Fence not attributable to this saga");
            }
            ObjectNode evidence = json.createObjectNode();
            evidence.set("snapshot", observation.rawOf(participant));
            sagas.completeStepReconciled(saga.id(), fence.step(), StepStatus.SUCCEEDED, "OrderFenced", null,
                    observation.of(participant).version(), json.writeValueAsString(evidence));
        }
        cases.resolve(c.id(), version, "RESUME", actor, null, observed);
        event(c.id(), "RESOLVED_RESUME", actor, Map.of("cell", "F38"));
        sagas.setSagaStatus(reload(saga), SagaStatus.RUNNING, null, saga.currentStep());
        engine.afterFences(sagas.findOrder(order.id()).orElseThrow(), reload(saga), null);
        return Result.of("RESOLVED_RESUME", "F38", "Fences proven from snapshots");
    }

    /** Persists reconstructed outcomes with {@code outcome_source = RECONCILIATION} (§6.8.3.1). */
    private void persist(SagaRow saga, Map<Step, ParticipantView.Receipt> proofs, Map<Step, StepStatus> proposed) {
        proofs.forEach((step, receipt) -> sagas.completeStepReconciled(saga.id(), step, proposed.get(step),
                receipt.outcome(), receipt.receiptId(), receipt.participantVersion(), null));
        if (!proofs.isEmpty()) {
            meters.counter("order_reconciliation_reconstructed_outcomes").increment(proofs.size());
        }
    }

    /** "Resume" cells: the saga runs again with the cell's commands (§6.2.4 SUSPENDED → RUNNING). */
    private void resume(OrderRow order, SagaRow saga, Decision decision) {
        if (saga.type() == SagaType.PLACEMENT) {
            Step command = decision.commands().getFirst();
            OrderRow advanced = advancePlacement(order, decision.orderAtApply());
            sagas.setSagaStatus(saga, SagaStatus.RUNNING, null, saga.currentStep());
            SagaRow running = reload(saga);
            Optional<StepRow> existing = sagas.step(saga.id(), command);
            if (existing.isEmpty()) {
                engine.arm(advanced, running, command, null);
            } else {
                if (running.currentStep() != command.stage()) {
                    sagas.setStage(running, command.stage());
                    running = reload(saga);
                }
                engine.issue(advanced, running, command, null);
            }
            return;
        }
        supersedeOpenSteps(saga, decision.cell(), decision.commands());
        sagas.setSagaStatus(saga, SagaStatus.RUNNING, null, saga.currentStep());
        sagas.resetWindow(reload(saga), timings.compensationRetryWindow());
        issueCommands(order, reload(saga), decision.commands(), decision.cell());
        engine.completeIfDone(sagas.findOrder(order.id()).orElseThrow(), reload(saga), null);
    }

    /** Inserts or re-issues each command's step; a refund that failed is re-armed with a new attempt. */
    private void issueCommands(OrderRow order, SagaRow saga, List<Step> commands, String cell) {
        for (Step command : commands) {
            Optional<StepRow> row = sagas.step(saga.id(), command);
            if (row.isEmpty()) {
                sagas.insertStep(saga.id(), command, StepStatus.PENDING, null, command == Step.REFUND_PAYMENT
                        ? UuidV7.generate(clock).toString() : SagaEngine.operationKey(saga, command));
            } else if (row.get().status() == StepStatus.FAILED && command == Step.REFUND_PAYMENT) {
                sagas.rearmRefund(saga.id(), UuidV7.generate(clock).toString());
            } else if (row.get().status() != StepStatus.PENDING && row.get().status() != StepStatus.IN_FLIGHT) {
                log.warn("Cell {} needs {} but its step is {}; not re-issued", cell, command, row.get().status());
                continue;
            }
            engine.issue(order, saga, command, null);
        }
    }

    /**
     * Open compensation steps whose result the cell no longer needs (the participant state already
     * decides it) are closed as superseded, never as succeeded.
     */
    private void supersedeOpenSteps(SagaRow saga, String cell, List<Step> keep) {
        for (StepRow row : engine.stepsOf(saga.id()).values()) {
            if (row.step().stage() != Step.Stage.FENCE_PARTICIPANTS && !keep.contains(row.step())
                    && (row.status() == StepStatus.PENDING || row.status() == StepStatus.IN_FLIGHT)) {
                sagas.supersedeStep(saga.id(), row.step(), cell);
            }
        }
    }

    private static final List<OrderStatus> FORWARD = List.of(OrderStatus.PENDING, OrderStatus.INVENTORY_RESERVED,
            OrderStatus.PAYMENT_AUTHORIZED, OrderStatus.INVENTORY_COMMITTED);

    /** Moves a placement-owned order forward (only) along the placement transitions to {@code target}. */
    private OrderRow advancePlacement(OrderRow order, OrderStatus target) {
        OrderRow current = sagas.findOrder(order.id()).orElseThrow();
        int from = FORWARD.indexOf(current.status());
        int to = FORWARD.indexOf(target);
        for (int i = from; i >= 0 && i < to; i++) {
            OrderStatus next = FORWARD.get(i).transitionTo(FORWARD.get(i + 1), SagaType.PLACEMENT);
            sagas.setOrderStatus(order.id(), FORWARD.get(i), next);
        }
        return sagas.findOrder(order.id()).orElseThrow();
    }

    /** The placement state a completion is applied from: L20 from INVENTORY_COMMITTED, L4 from PENDING. */
    private static OrderStatus previousOf(OrderStatus outcome, OrderRow order) {
        return outcome == OrderStatus.CONFIRMED ? OrderStatus.INVENTORY_COMMITTED : order.status();
    }

    /** L20: amount, currency and lines all equal the order's. */
    private boolean captureMatchesOrder(OrderRow order, Observation observation) {
        ParticipantView payment = observation.payment();
        if (payment.amount() == null || payment.amount().compareTo(order.totalAmount()) != 0
                || !order.currency().equals(payment.currency())) {
            return false;
        }
        Map<String, Integer> ordered = sagas.lines(order.id()).stream()
                .collect(Collectors.toMap(LineRow::sku, LineRow::quantity));
        Map<String, Integer> reserved = observation.inventory().lines().stream()
                .collect(Collectors.toMap(ParticipantView.Line::sku, ParticipantView.Line::quantity, Integer::sum));
        return ordered.equals(reserved);
    }

    // =============================================================================================
    // Operator actions (§6.8.5, §6.8.8)
    // =============================================================================================

    /** {@code RETRY}: resets the attempt budget and runs the matrix now; conflicts remain conflicts. */
    public Result retry(CaseRecord c, String actor, Audit audit) {
        if ("INVARIANT_VIOLATION".equals(c.reason()) || "INTENT_UNAVAILABLE".equals(c.reason()) || c.closing()) {
            return rejected(audit, "RETRY does not apply to " + c.reason() + "; use QUARANTINE_SAGA, "
                    + "ASSIGN_INTENT or CLOSE");
        }
        // The attempt budget is reset in the run's own transaction, together with its effects.
        return run(c.id(), actor, true, result -> {
            cases.resetAttempts(c.id());
            audit.record(result);
        });
    }

    /**
     * {@code RETRY_REFUND}: a fresh refundAttemptId for a {@code REFUND_FAILED} payment; a payment
     * still {@code REFUND_PENDING} is reattached instead (no second refund).
     */
    public Result retryRefund(CaseRecord c, String actor, String note, Audit audit) {
        Optional<SagaRow> saga = Optional.ofNullable(c.sagaId()).flatMap(sagas::findSaga);
        if (saga.isEmpty() || saga.get().type() == SagaType.PLACEMENT) {
            return rejected(audit, "RETRY_REFUND needs a CANCELLATION or REFUND saga");
        }
        Optional<Long> claimed = transactions.execute(s -> cases.claim(c.id(), actor, timings.claimTtl(), true));
        if (claimed.isEmpty()) {
            return Result.of("NOT_CLAIMED", null, "Another run owns the case");
        }
        long version = claimed.get();
        Optional<Snapshot> snapshot = validate(c, version, actor, audit);
        if (snapshot.isEmpty()) {
            return INTENT_UNAVAILABLE;
        }
        Observation observation;
        try {
            observation = participants.observe(c.orderId());
        } catch (ParticipantUnreachable e) {
            return unreachable(c, version, true, e, audit);
        }
        return inTransaction(audit, () -> {
            OrderRow order = sagas.lockOrder(c.orderId()).orElseThrow();
            if (!cases.holds(cases.lock(c.id()).orElseThrow(), version)) {
                return Result.of("NOT_CLAIMED", null, "The claim was taken over");
            }
            SagaRow current = sagas.findSaga(c.sagaId()).orElseThrow();
            String observed = observationJson(observation);
            String payment = observation.payment().status();
            boolean fenced = observation.payment().acceptedGeneration() == current.generation()
                    && observation.inventory().acceptedGeneration() == current.generation();
            if (!fenced || !("REFUND_FAILED".equals(payment) || "REFUND_PENDING".equals(payment))) {
                cases.awaitOperator(c.id(), version, c.reason(), observed);
                return Result.of("REJECTED", null, "Payment is " + payment + (fenced ? "" : " (generation conflict)")
                        + "; RETRY_REFUND needs REFUND_FAILED");
            }
            Optional<StepRow> refund = sagas.step(current.id(), Step.REFUND_PAYMENT);
            String attempt = UuidV7.generate(clock).toString();
            if (refund.isEmpty()) {
                sagas.insertStep(current.id(), Step.REFUND_PAYMENT, StepStatus.PENDING, null, attempt);
            } else if (refund.get().status() == StepStatus.FAILED) {
                sagas.rearmRefund(current.id(), attempt);
            }
            String key = sagas.step(current.id(), Step.REFUND_PAYMENT).orElseThrow().operationKey();
            cases.resolve(c.id(), version, "RESUME", actor, note, observed);
            event(c.id(), "RETRY_REFUND", actor, Map.of("refundAttemptId", key, "previous",
                    refund.map(StepRow::operationKey).orElse("none"), "payment", payment));
            sagas.setSagaStatus(current, SagaStatus.RUNNING, null, current.currentStep());
            sagas.resetWindow(reload(current), timings.compensationRetryWindow());
            engine.issue(order, reload(current), Step.REFUND_PAYMENT, null);
            return Result.of("RESOLVED_RESUME", "RETRY_REFUND",
                    "REFUND_PENDING".equals(payment) ? "Reattached to the pending refund" : "New refund attempt " + key);
        });
    }

    /**
     * {@code HANDOFF_TO_CANCELLATION}: a suspended placement with {@code INTENT_CONFLICT} or
     * {@code OUTCOME_UNRESOLVED} is handed off; compensation waits for both fences of the new
     * generation, so pre-handoff observations are advisory only.
     */
    public Result handoffToCancellation(CaseRecord c, String actor, String note, Audit audit) {
        Optional<SagaRow> saga = Optional.ofNullable(c.sagaId()).flatMap(sagas::findSaga);
        if (saga.isEmpty() || saga.get().type() != SagaType.PLACEMENT || saga.get().status() != SagaStatus.SUSPENDED
                || !("INTENT_CONFLICT".equals(c.reason()) || "OUTCOME_UNRESOLVED".equals(c.reason()))) {
            return rejected(audit, "HANDOFF_TO_CANCELLATION needs a suspended PLACEMENT with "
                    + "INTENT_CONFLICT or OUTCOME_UNRESOLVED");
        }
        Optional<Long> claimed = transactions.execute(s -> cases.claim(c.id(), actor, timings.claimTtl(), true));
        if (claimed.isEmpty()) {
            return Result.of("NOT_CLAIMED", null, "Another run owns the case");
        }
        long version = claimed.get();
        Optional<Snapshot> snapshot = validate(c, version, actor, audit);
        if (snapshot.isEmpty()) {
            return INTENT_UNAVAILABLE;
        }
        String advisory = advisoryObservation(c.orderId());
        return inTransaction(audit, () -> {
            OrderRow order = sagas.lockOrder(c.orderId()).orElseThrow();
            if (!cases.holds(cases.lock(c.id()).orElseThrow(), version)) {
                return Result.of("NOT_CLAIMED", null, "The claim was taken over");
            }
            cases.resolve(c.id(), version, "HANDOFF", actor, note, advisory);
            event(c.id(), "RESOLVED_HANDOFF", actor, Map.of("action", "HANDOFF_TO_CANCELLATION"));
            UUID successor = engine.handoff(order, sagas.findSaga(c.sagaId()).orElseThrow(), Trigger.OPERATOR_HANDOFF,
                    null);
            return Result.of("RESOLVED_HANDOFF", null, "Cancellation " + successor + " is fencing both participants");
        });
    }

    /**
     * {@code QUARANTINE_SAGA} (§6.8.8 steps 2–3): raw snapshot, then a version-checked status-only
     * update; no command derived and the order unchanged. The case returns to the operator.
     */
    public Result quarantine(CaseRecord c, String actor, String note, Audit audit) {
        if (!"INTENT_UNAVAILABLE".equals(c.reason()) || c.sagaId() == null) {
            return rejected(audit, "QUARANTINE_SAGA needs an INTENT_UNAVAILABLE case with a saga");
        }
        Optional<Long> claimed = transactions.execute(s -> cases.claim(c.id(), actor, timings.claimTtl(), true));
        if (claimed.isEmpty()) {
            return Result.of("NOT_CLAIMED", null, "Another run owns the case");
        }
        long version = claimed.get();
        return inTransaction(audit, () -> {
            sagas.lockOrder(c.orderId()).orElseThrow();
            if (!cases.holds(cases.lock(c.id()).orElseThrow(), version)) {
                return Result.of("NOT_CLAIMED", null, "The claim was taken over");
            }
            String raw = sagas.rawSagaStatus(c.sagaId()).orElse("?");
            if ("COMPLETED".equals(raw) || "HANDED_OFF".equals(raw) || "QUARANTINED".equals(raw)) {
                cases.awaitOperator(c.id(), version, c.reason(), null);
                return Result.of("REJECTED", null, "Saga is already " + raw);
            }
            long sagaVersion = sagas.rawSagaVersion(c.sagaId()).orElseThrow();
            sagas.quarantine(c.sagaId(), c.id(), sagaVersion, actor, note);
            cases.awaitOperator(c.id(), version, "INTENT_UNAVAILABLE", null);
            event(c.id(), "QUARANTINED", actor, Map.of("sagaId", c.sagaId().toString(), "snapshotVersion",
                    sagaVersion, "previousStatus", raw));
            meters.counter("order_sagas_quarantined").increment();
            return Result.of("QUARANTINED", null, "Saga " + c.sagaId() + " quarantined");
        });
    }

    /**
     * {@code ASSIGN_INTENT} (§6.8.8 step 5): an owner-derived successor at {@code FENCE_PARTICIPANTS}
     * after the suspect saga is quarantined; its steps come from the post-fence snapshots.
     */
    public Result assignIntent(CaseRecord c, String actor, String note, Audit audit) {
        if (!"INTENT_UNAVAILABLE".equals(c.reason()) || c.sagaId() == null
                || !"QUARANTINED".equals(sagas.rawSagaStatus(c.sagaId()).orElse(null))) {
            return rejected(audit, "ASSIGN_INTENT needs an INTENT_UNAVAILABLE case whose saga is "
                    + "QUARANTINED");
        }
        OrderRow peek = sagas.findOrder(c.orderId()).orElseThrow();
        if (peek.status() == OrderStatus.CONFIRMED || peek.status() == OrderStatus.REJECTED) {
            return rejected(audit, "A " + peek.status() + " order gets no assigned saga; use CLOSE");
        }
        Optional<Long> claimed = transactions.execute(s -> cases.claim(c.id(), actor, timings.claimTtl(), true));
        if (claimed.isEmpty()) {
            return Result.of("NOT_CLAIMED", null, "Another run owns the case");
        }
        long version = claimed.get();
        String advisory = advisoryObservation(c.orderId());
        return inTransaction(audit, () -> {
            OrderRow order = sagas.lockOrder(c.orderId()).orElseThrow();
            if (!cases.holds(cases.lock(c.id()).orElseThrow(), version)) {
                return Result.of("NOT_CLAIMED", null, "The claim was taken over");
            }
            cases.resolve(c.id(), version, "ASSIGN_INTENT", actor, note, advisory);
            UUID successor = engine.assignIntent(order, c.sagaId(), c.id(), actor);
            event(c.id(), "RESOLVED_ASSIGN_INTENT", actor, Map.of("successorSagaId", successor.toString()));
            return Result.of("RESOLVED_ASSIGN_INTENT", null, "Saga " + successor + " is fencing both participants");
        });
    }

    /**
     * {@code CLOSE} (§6.8.5, §6.2.6): a final order is closed only after a fence-only generation
     * increment is acknowledged by both participants and fresh queries prove I1–I4. The first call
     * fences; once both acknowledgements are durable the case becomes due and a run (or a repeated
     * CLOSE) verifies. Idempotent per case: the recorded generation is reused.
     */
    public Result close(CaseRecord c, String actor, String note, Audit audit) {
        OrderRow peek = sagas.findOrder(c.orderId()).orElseThrow();
        if (!peek.status().isTerminal() && peek.status() != OrderStatus.CONFIRMED) {
            return rejected(audit, "CLOSE needs a final order; " + peek.status()
                    + " needs an owner-derived saga (ASSIGN_INTENT or a handoff)");
        }
        Optional<Long> claimed = transactions.execute(s -> cases.claim(c.id(), actor, timings.claimTtl(), true));
        if (claimed.isEmpty()) {
            return Result.of("NOT_CLAIMED", null, "Another run owns the case");
        }
        long version = claimed.get();
        CaseRecord current = cases.find(c.id()).orElseThrow();
        if (current.closing()) {
            return verifyClose(current, version, actor, true, audit);
        }
        return inTransaction(audit, () -> {
            OrderRow order = sagas.lockOrder(c.orderId()).orElseThrow();
            if (!cases.holds(cases.lock(c.id()).orElseThrow(), version)) {
                return Result.of("NOT_CLAIMED", null, "The claim was taken over");
            }
            try {
                sagas.requireNoActiveSaga(order.id());
            } catch (IllegalStateException active) {
                cases.awaitOperator(c.id(), version, c.reason(), null);
                return Result.of("REJECTED", null, "The order still has an active saga; quarantine it first");
            }
            long generation = sagas.incrementGeneration(order.id(), order.status(), order.status(), "CLOSE", actor,
                    c.id(), c.sagaId(), null);
            cases.startCloseFence(c.id(), version, generation, timings.stepTimeout());
            appendCaseFences(order.id(), c.id(), generation);
            event(c.id(), "CLOSE_FENCING", actor, Map.of("generation", generation));
            return Result.of("CLOSE_FENCING", null, "Fencing generation " + generation + " at both participants");
        });
    }

    /** The second half of CLOSE: both fences durable, fresh queries prove the final-state invariant. */
    private Result verifyClose(CaseRecord c, long version, String actor, boolean operator, Audit audit) {
        if (!c.bothFenced()) {
            return inTransaction(audit, () -> {
                cases.awaitOperator(c.id(), version, c.reason(), null);
                return Result.of("CLOSE_FENCING", null, "Waiting for both fence acknowledgements");
            });
        }
        Observation observation;
        try {
            observation = participants.observe(c.orderId());
        } catch (ParticipantUnreachable e) {
            return unreachable(c, version, operator, e, audit);
        }
        return inTransaction(audit, () -> {
            OrderRow order = sagas.lockOrder(c.orderId()).orElseThrow();
            if (!cases.holds(cases.lock(c.id()).orElseThrow(), version)) {
                return Result.of("NOT_CLAIMED", null, "The claim was taken over");
            }
            String observed = observationJson(observation);
            long generation = c.fenceGeneration();
            if (observation.inventory().acceptedGeneration() != generation
                    || observation.payment().acceptedGeneration() != generation) {
                cases.awaitOperator(c.id(), version, "INTENT_CONFLICT", observed);
                event(c.id(), "CONFLICT", actor, Map.of("cell", "C0", "generation", generation));
                return Result.of("AWAITING_OPERATOR", "C0", "Participant generation differs from the CLOSE fence");
            }
            boolean finalOrder = order.status().isTerminal() || order.status() == OrderStatus.CONFIRMED;
            Optional<String> violated = finalOrder ? Invariants.violated(order.status(),
                    observation.payment().status(), observation.inventory().status()) : Optional.of("not final");
            if (violated.isPresent()) {
                cases.awaitOperator(c.id(), version, "INTENT_CONFLICT", observed);
                event(c.id(), "CLOSE_REFUSED", actor, Map.of("violated", violated.get()));
                return Result.of("AWAITING_OPERATOR", violated.get(), "Invariant does not hold; not closed");
            }
            cases.resolve(c.id(), version, "CLOSE", actor, null, observed);
            event(c.id(), "RESOLVED_CLOSE", actor, Map.of("generation", generation));
            return Result.of("RESOLVED_CLOSE", null, "Invariant proven at generation " + generation);
        });
    }

    /** F38 for fence-only CLOSE: unacknowledged case fences are re-issued with the same generation. */
    public int reissueCloseFences(int limit) {
        int reissued = 0;
        for (UUID caseId : cases.closeFencesDue(limit)) {
            reissued += transactions.execute(s -> {
                CaseRecord c = cases.find(caseId).orElseThrow();
                sagas.lockOrder(c.orderId()).orElseThrow();
                CaseRecord locked = cases.lock(caseId).orElseThrow();
                if (!locked.closing() || "RESOLVED".equals(locked.status())) {
                    return 0;
                }
                appendCaseFences(c.orderId(), c.id(), locked.fenceGeneration(), locked.fenceInventoryStatus(),
                        locked.fencePaymentStatus());
                cases.touchCloseFence(caseId, timings.stepTimeout());
                return 1;
            });
        }
        return reissued;
    }

    private void appendCaseFences(UUID orderId, UUID caseId, long generation) {
        appendCaseFences(orderId, caseId, generation, "PENDING", "PENDING");
    }

    /** {@code FenceOrder} with {@code sagaId = null} and the case as the control operation (§6.2.6). */
    private void appendCaseFences(UUID orderId, UUID caseId, long generation, String inventoryStatus,
                                  String paymentStatus) {
        String aggregate = orderId.toString();
        if ("PENDING".equals(inventoryStatus)) {
            outbox.append(InventoryContracts.FENCE_ORDER, "Order", aggregate, new InventoryMessages.FenceOrder(orderId,
                    generation - 1, generation, caseId, null, caseId, Step.FENCE_INVENTORY.name()), orderId, null);
        }
        if ("PENDING".equals(paymentStatus)) {
            outbox.append(PaymentContracts.FENCE_ORDER, "Order", aggregate, new PaymentMessages.FenceOrder(orderId,
                    generation - 1, generation, caseId, null, caseId, Step.FENCE_PAYMENT.name()), orderId, null);
        }
    }

    // =============================================================================================
    // helpers
    // =============================================================================================

    /** Pre-fence observations recorded for operator visibility only (§6.8.8 step 4). */
    private String advisoryObservation(UUID orderId) {
        try {
            Observation observation = participants.observe(orderId);
            ObjectNode node = (ObjectNode) json.readTree(observationJson(observation));
            node.put("advisory", true);
            return json.writeValueAsString(node);
        } catch (ParticipantUnreachable e) {
            return observationJson(Map.of("advisory", true, "unreachable", e.getMessage()));
        }
    }

    private String observationJson(Observation observation) {
        ObjectNode node = json.createObjectNode();
        node.set("inventory", observation.inventoryRaw());
        node.set("payment", observation.paymentRaw());
        node.put("observedAt", clock.instant().toString());
        return json.writeValueAsString(node);
    }

    private String observationJson(Map<String, ?> detail) {
        return json.writeValueAsString(detail);
    }

    private void event(UUID caseId, String event, String actor, Map<String, ?> detail) {
        sagas.insertCaseEvent(UuidV7.generate(clock), caseId, event, actor, json.writeValueAsString(detail));
    }

    private SagaRow reload(SagaRow saga) {
        return sagas.findSaga(saga.id()).orElseThrow();
    }
}
