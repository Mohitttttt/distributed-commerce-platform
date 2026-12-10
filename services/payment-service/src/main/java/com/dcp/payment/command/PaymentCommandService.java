package com.dcp.payment.command;

import com.dcp.events.MessageContract;
import com.dcp.events.MessageEnvelope;
import com.dcp.events.payment.PaymentContracts;
import com.dcp.events.payment.PaymentMessages.AuthorizePayment;
import com.dcp.events.payment.PaymentMessages.CapturePayment;
import com.dcp.events.payment.PaymentMessages.FenceOrder;
import com.dcp.events.payment.PaymentMessages.OrderFenceRejected;
import com.dcp.events.payment.PaymentMessages.OrderFenced;
import com.dcp.events.payment.PaymentMessages.PaymentAuthorized;
import com.dcp.events.payment.PaymentMessages.PaymentCaptureFailed;
import com.dcp.events.payment.PaymentMessages.PaymentCaptured;
import com.dcp.events.payment.PaymentMessages.PaymentDeclined;
import com.dcp.events.payment.PaymentMessages.PaymentRefundFailed;
import com.dcp.events.payment.PaymentMessages.PaymentRefunded;
import com.dcp.events.payment.PaymentMessages.PaymentSnapshot;
import com.dcp.events.payment.PaymentMessages.PaymentState;
import com.dcp.events.payment.PaymentMessages.PaymentVoidRejected;
import com.dcp.events.payment.PaymentMessages.PaymentVoided;
import com.dcp.events.payment.PaymentMessages.RefundPayment;
import com.dcp.events.payment.PaymentMessages.StaleSagaCommandRejected;
import com.dcp.events.payment.PaymentMessages.VoidPayment;
import com.dcp.messaging.inbox.PermanentMessageException;
import com.dcp.messaging.outbox.OutboxWriter;
import com.dcp.payment.command.PaymentRepository.Fence;
import com.dcp.payment.command.PaymentRepository.Payment;
import com.dcp.payment.command.PaymentRepository.Receipt;
import com.dcp.payment.command.PaymentRepository.RefundAttempt;
import com.dcp.payment.config.PaymentProperties;
import com.dcp.payment.domain.FenceDecision;
import com.dcp.payment.domain.PaymentStatus;
import com.dcp.payment.domain.SimulationRules;
import com.dcp.web.id.UuidV7;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/**
 * The payment side of the saga protocol (PROJECT_SPEC.md §4.6, §5.3, §6.3). Every handler runs
 * inside the consumer's transaction (the {@code processed_message} insert, the effect, the receipt
 * and the reply outbox row commit together) and starts by locking the order's
 * {@code PaymentOrderFence}:
 *
 * <ul>
 *   <li>a fence advances the accepted generation by exactly one, or is answered idempotently;</li>
 *   <li>a command without a fence row, or whose generation is not the accepted one, is rejected with
 *       {@code StaleSagaCommandRejected} before any payment lookup or mutation;</li>
 *   <li>a command already recorded under its operation key re-emits the recorded reply (F16);</li>
 *   <li>otherwise the effect is applied and an immutable receipt is written (§6.8.3.1).</li>
 * </ul>
 *
 * A refund is asynchronous: {@code RefundPayment} moves the payment to {@code REFUND_PENDING} with a
 * durable attempt; the {@link PaymentScheduler} settles it and only then writes the receipt and the
 * reply. A re-issued refund while its attempt is pending reattaches to it and never starts a second
 * refund.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
public class PaymentCommandService {

    public static final String PARTICIPANT = "payment-service";
    public static final String ORDER_VOIDED = "ORDER_VOIDED";
    public static final String PAYMENT_EXISTS = "PAYMENT_EXISTS";
    public static final String PAYMENT_NOT_FOUND = "PAYMENT_NOT_FOUND";
    public static final String AUTHORIZATION_EXPIRED = "AUTHORIZATION_EXPIRED";
    public static final String PAYMENT_NOT_CAPTURABLE = "PAYMENT_NOT_CAPTURABLE";
    public static final String ALREADY_CAPTURED = "ALREADY_CAPTURED";
    public static final String NOT_CAPTURED = "NOT_CAPTURED";
    public static final String AMOUNT_MISMATCH = "AMOUNT_MISMATCH";
    public static final String INVALID_AMOUNT = "INVALID_AMOUNT";
    /** Receipt reason of a command whose generation is not the accepted one. */
    public static final String STALE_GENERATION = "STALE_GENERATION";

    private static final Logger log = LoggerFactory.getLogger(PaymentCommandService.class);
    private static final Map<String, MessageContract<?>> REPLIES = Stream.of(PaymentContracts.AUTHORIZED,
                    PaymentContracts.DECLINED, PaymentContracts.CAPTURED, PaymentContracts.CAPTURE_FAILED,
                    PaymentContracts.VOIDED, PaymentContracts.VOID_REJECTED, PaymentContracts.REFUNDED,
                    PaymentContracts.REFUND_FAILED)
            .collect(Collectors.toMap(MessageContract::messageType, Function.identity()));

    private final PaymentRepository repository;
    private final OutboxWriter outbox;
    private final PaymentProperties properties;
    private final SimulationRules rules;
    private final FailureInjector failures;
    private final JsonMapper json;
    private final Clock clock;
    private final MeterRegistry meters;

    public PaymentCommandService(PaymentRepository repository, OutboxWriter outbox, PaymentProperties properties,
                                 FailureInjector failures, JsonMapper json, Clock clock, MeterRegistry meters) {
        this.repository = repository;
        this.outbox = outbox;
        this.properties = properties;
        this.rules = properties.simulation().rules();
        this.failures = failures;
        this.json = json;
        this.clock = clock;
        this.meters = meters;
    }

    // ---- FenceOrder -------------------------------------------------------------------------

    public Reply fence(MessageEnvelope<FenceOrder> envelope) {
        FenceOrder command = envelope.payload();
        if (command.orderId() == null || command.controlOperationId() == null || command.step() == null
                || (command.sagaId() == null) == (command.caseId() == null)) {
            throw new PermanentMessageException("FenceOrder needs orderId, controlOperationId, step and exactly "
                    + "one of sagaId/caseId");
        }
        UUID orderId = command.orderId();
        Optional<Fence> fence = repository.lockFence(orderId);
        if (fence.isEmpty() && command.expectedPreviousGeneration() == 0 && command.newGeneration() == 1
                && repository.insertFirstFence(orderId, command.controlOperationId(), command.sagaId(),
                command.caseId(), command.step())) {
            meters.counter("payment_fences", "outcome", "accepted").increment();
            return fenced(envelope, 1);
        }
        if (fence.isEmpty()) {
            fence = repository.lockFence(orderId); // a concurrent first fence may have created it
        }
        long current = fence.map(Fence::acceptedGeneration).orElse(0L);
        FenceDecision decision = FenceDecision.decide(current, fence.map(Fence::lastControlOperationId).orElse(null),
                command.expectedPreviousGeneration(), command.newGeneration(), command.controlOperationId());
        meters.counter("payment_fences", "outcome", decision.kind().name().toLowerCase()).increment();
        return switch (decision.kind()) {
            case DUPLICATE -> fenced(envelope, current);
            case ACCEPT -> {
                repository.advanceFence(orderId, command.newGeneration(), command.controlOperationId(),
                        command.sagaId(), command.caseId(), command.step());
                repository.setAcceptedGeneration(orderId, command.newGeneration());
                yield fenced(envelope, command.newGeneration());
            }
            case REJECT -> {
                log.warn("Fence for order {} rejected ({}): accepted {}, expected {}, new {}", orderId,
                        decision.reason(), current, command.expectedPreviousGeneration(), command.newGeneration());
                yield emit(orderId, envelope, PaymentContracts.ORDER_FENCE_REJECTED,
                        new OrderFenceRejected(PARTICIPANT, orderId, command.controlOperationId(), command.sagaId(),
                                command.caseId(), command.step(), decision.reason(), current));
            }
        };
    }

    private Reply fenced(MessageEnvelope<FenceOrder> envelope, long generation) {
        FenceOrder command = envelope.payload();
        return emit(command.orderId(), envelope, PaymentContracts.ORDER_FENCED,
                new OrderFenced(PARTICIPANT, command.orderId(), command.controlOperationId(), command.sagaId(),
                        command.caseId(), command.step(), generation, snapshot(command.orderId())));
    }

    /** The participant snapshot (§6.3, §6.8.3.1): generation, payment and recent receipts. */
    public PaymentSnapshot snapshot(UUID orderId) {
        Optional<Fence> fence = repository.findFence(orderId);
        PaymentState payment = repository.findPayment(orderId).map(p -> new PaymentState(p.id(), p.status().name(),
                p.version(), p.acceptedGeneration(), p.amount(), p.currency(), p.authorizationExpiresAt()))
                .orElse(null);
        var receipts = repository.recentReceipts(orderId, properties.receiptHistory()).stream()
                .map(r -> new com.dcp.events.payment.PaymentMessages.Receipt(r.id(), r.sagaGeneration(), r.sagaId(),
                        r.step(), r.operationKey(), r.commandType(), r.outcome(), r.reason(), r.resultingState(),
                        r.participantVersion(), r.completedAt()))
                .toList();
        return new PaymentSnapshot(orderId, fence.map(Fence::acceptedGeneration).orElse(0L),
                fence.map(Fence::lastControlOperationId).orElse(null), payment, receipts);
    }

    // ---- business commands ------------------------------------------------------------------

    /** Identity of one saga command (§6.3); echoed in replies and keys its receipt. */
    record Operation(UUID orderId, UUID sagaId, String step, long generation, String operationKey,
                     String commandType, MessageEnvelope<?> envelope) {

        Operation {
            if (orderId == null || sagaId == null || step == null || step.isBlank() || operationKey == null
                    || operationKey.isBlank() || operationKey.length() > 200 || generation < 1) {
                throw new PermanentMessageException(commandType + " needs orderId, sagaId, step, operationKey "
                        + "and a generation >= 1");
            }
        }
    }

    public Optional<Reply> authorize(MessageEnvelope<AuthorizePayment> envelope) {
        AuthorizePayment c = envelope.payload();
        Operation op = new Operation(c.orderId(), c.sagaId(), c.step(), c.sagaGeneration(), c.operationKey(),
                "AuthorizePayment", envelope);
        Optional<Optional<Reply>> settled = admit(op);
        if (settled.isPresent()) {
            return settled.get();
        }
        failures.beforeEffect(op.commandType());
        Optional<Payment> existing = repository.lockPayment(op.orderId());
        if (existing.isPresent()) {
            Payment p = existing.get();
            // A void tombstone (or any earlier payment) is never overwritten: a late authorization after
            // a void is declined, so no hold can appear behind a cancellation (§4.6, F21).
            String reason = p.status() == PaymentStatus.VOIDED && p.amount() == null ? ORDER_VOIDED : PAYMENT_EXISTS;
            return Optional.of(declined(op, reason, p.status(), p.version()));
        }
        UUID paymentId = UuidV7.generate(clock);
        if (c.amount() == null || c.amount().signum() <= 0 || c.amount().scale() > 2 || c.currency() == null
                || c.currency().length() != 3) {
            repository.insertPayment(paymentId, op.orderId(), c.customerId(), null, null, PaymentStatus.DECLINED,
                    INVALID_AMOUNT, null, op.generation());
            repository.operation(UuidV7.generate(clock), paymentId, "DECLINE", null, op.generation(), INVALID_AMOUNT);
            return Optional.of(declined(op, INVALID_AMOUNT, PaymentStatus.DECLINED, 0));
        }
        Optional<String> decline = rules.authorizationDecline(c.amount());
        if (decline.isPresent()) {
            repository.insertPayment(paymentId, op.orderId(), c.customerId(), c.amount(), c.currency(),
                    PaymentStatus.DECLINED, decline.get(), null, op.generation());
            repository.operation(UuidV7.generate(clock), paymentId, "DECLINE", null, op.generation(), decline.get());
            meters.counter("payment_outcomes", "operation", "authorize", "status", "declined").increment();
            return Optional.of(declined(op, decline.get(), PaymentStatus.DECLINED, 0));
        }
        repository.insertPayment(paymentId, op.orderId(), c.customerId(), c.amount(), c.currency(),
                PaymentStatus.AUTHORIZED, null, properties.authorizationTtl(), op.generation());
        repository.operation(UuidV7.generate(clock), paymentId, "AUTHORIZE", null, op.generation(), "AUTHORIZED");
        Payment created = repository.findPayment(op.orderId()).orElseThrow();
        meters.counter("payment_outcomes", "operation", "authorize", "status", "authorized").increment();
        Reply reply = emit(op.orderId(), envelope, PaymentContracts.AUTHORIZED, new PaymentAuthorized(op.orderId(),
                op.sagaId(), op.step(), op.generation(), op.operationKey(), paymentId,
                created.authorizationExpiresAt()));
        record(op, reply, reply.type(), null, PaymentStatus.AUTHORIZED.name(), created.version());
        return Optional.of(reply);
    }

    private Reply declined(Operation op, String reason, PaymentStatus state, long version) {
        Reply reply = emit(op.orderId(), op.envelope(), PaymentContracts.DECLINED, new PaymentDeclined(op.orderId(),
                op.sagaId(), op.step(), op.generation(), op.operationKey(), reason));
        record(op, reply, reply.type(), reason, state.name(), version);
        return reply;
    }

    public Optional<Reply> capture(MessageEnvelope<CapturePayment> envelope) {
        CapturePayment c = envelope.payload();
        Operation op = new Operation(c.orderId(), c.sagaId(), c.step(), c.sagaGeneration(), c.operationKey(),
                "CapturePayment", envelope);
        Optional<Optional<Reply>> settled = admit(op);
        if (settled.isPresent()) {
            return settled.get();
        }
        failures.beforeEffect(op.commandType());
        Optional<Payment> found = repository.lockPayment(op.orderId());
        if (found.isEmpty()) {
            return Optional.of(captureFailed(op, PAYMENT_NOT_FOUND, null, 0));
        }
        Payment p = found.get();
        return Optional.of(switch (p.status()) {
            case AUTHORIZED -> {
                if (!p.authorizationExpiresAt().isAfter(repository.now())) {
                    // The window has passed by database time: the authorization is expired, whether or
                    // not the sweeper got to it first (§4.6).
                    long version = expire(p, op.generation());
                    yield captureFailed(op, AUTHORIZATION_EXPIRED, PaymentStatus.EXPIRED, version);
                }
                Optional<String> failure = rules.captureFailure(p.amount());
                if (failure.isPresent()) {
                    repository.operation(UuidV7.generate(clock), p.id(), "CAPTURE_FAIL", null, op.generation(),
                            failure.get());
                    yield captureFailed(op, failure.get(), p.status(), p.version());
                }
                long version = repository.transition(p, PaymentStatus.CAPTURED, null);
                repository.operation(UuidV7.generate(clock), p.id(), "CAPTURE", null, op.generation(), "CAPTURED");
                meters.counter("payment_outcomes", "operation", "capture", "status", "captured").increment();
                yield captured(op, p.id(), PaymentStatus.CAPTURED, version);
            }
            case CAPTURED, REFUND_PENDING, REFUND_FAILED, REFUNDED -> captured(op, p.id(), p.status(), p.version());
            case EXPIRED -> captureFailed(op, AUTHORIZATION_EXPIRED, p.status(), p.version());
            case VOIDED, DECLINED -> captureFailed(op, PAYMENT_NOT_CAPTURABLE, p.status(), p.version());
        });
    }

    private Reply captured(Operation op, UUID paymentId, PaymentStatus state, long version) {
        Reply reply = emit(op.orderId(), op.envelope(), PaymentContracts.CAPTURED, new PaymentCaptured(op.orderId(),
                op.sagaId(), op.step(), op.generation(), op.operationKey(), paymentId));
        record(op, reply, reply.type(), null, state.name(), version);
        return reply;
    }

    private Reply captureFailed(Operation op, String reason, PaymentStatus state, long version) {
        meters.counter("payment_outcomes", "operation", "capture", "status", "failed").increment();
        Reply reply = emit(op.orderId(), op.envelope(), PaymentContracts.CAPTURE_FAILED, new PaymentCaptureFailed(
                op.orderId(), op.sagaId(), op.step(), op.generation(), op.operationKey(), reason));
        record(op, reply, reply.type(), reason, state == null ? null : state.name(), version);
        return reply;
    }

    public Optional<Reply> voidPayment(MessageEnvelope<VoidPayment> envelope) {
        VoidPayment c = envelope.payload();
        Operation op = new Operation(c.orderId(), c.sagaId(), c.step(), c.sagaGeneration(), c.operationKey(),
                "VoidPayment", envelope);
        Optional<Optional<Reply>> settled = admit(op);
        if (settled.isPresent()) {
            return settled.get();
        }
        failures.beforeEffect(op.commandType());
        Optional<Payment> found = repository.lockPayment(op.orderId());
        if (found.isEmpty()) {
            // Tombstone: a late AuthorizePayment for this order is declined with ORDER_VOIDED.
            UUID id = UuidV7.generate(clock);
            repository.insertPayment(id, op.orderId(), null, null, null, PaymentStatus.VOIDED, null, null,
                    op.generation());
            repository.operation(UuidV7.generate(clock), id, "TOMBSTONE", null, op.generation(), "VOIDED");
            return Optional.of(voided(op, PaymentStatus.VOIDED, 0));
        }
        Payment p = found.get();
        return Optional.of(switch (p.status()) {
            case AUTHORIZED -> {
                long version = repository.transition(p, PaymentStatus.VOIDED, null);
                repository.operation(UuidV7.generate(clock), p.id(), "VOID", null, op.generation(), "VOIDED");
                meters.counter("payment_outcomes", "operation", "void", "status", "voided").increment();
                yield voided(op, PaymentStatus.VOIDED, version);
            }
            // No funds held: nothing to release, the reply reports the state as it is.
            case VOIDED, DECLINED, EXPIRED -> voided(op, p.status(), p.version());
            case CAPTURED, REFUND_PENDING, REFUND_FAILED, REFUNDED -> {
                Reply reply = emit(op.orderId(), envelope, PaymentContracts.VOID_REJECTED, new PaymentVoidRejected(
                        op.orderId(), op.sagaId(), op.step(), op.generation(), op.operationKey(), ALREADY_CAPTURED));
                record(op, reply, reply.type(), ALREADY_CAPTURED, p.status().name(), p.version());
                meters.counter("payment_outcomes", "operation", "void", "status", "rejected").increment();
                yield reply;
            }
        });
    }

    private Reply voided(Operation op, PaymentStatus state, long version) {
        Reply reply = emit(op.orderId(), op.envelope(), PaymentContracts.VOIDED, new PaymentVoided(op.orderId(),
                op.sagaId(), op.step(), op.generation(), op.operationKey(), state.name()));
        record(op, reply, reply.type(), null, state.name(), version);
        return reply;
    }

    public Optional<Reply> refund(MessageEnvelope<RefundPayment> envelope) {
        RefundPayment c = envelope.payload();
        Operation op = new Operation(c.orderId(), c.sagaId(), c.step(), c.sagaGeneration(), c.operationKey(),
                "RefundPayment", envelope);
        if (c.refundAttemptId() == null) {
            throw new PermanentMessageException("RefundPayment needs a refundAttemptId");
        }
        Optional<Optional<Reply>> settled = admit(op);
        if (settled.isPresent()) {
            return settled.get();
        }
        failures.beforeEffect(op.commandType());
        Optional<Payment> found = repository.lockPayment(op.orderId());
        if (found.isEmpty()) {
            return Optional.of(refundFailed(op, c.refundAttemptId(), NOT_CAPTURED, null, 0));
        }
        Payment p = found.get();
        switch (p.status()) {
            case CAPTURED, REFUND_FAILED -> {
                if (c.amount() == null || c.amount().compareTo(p.amount()) != 0
                        || !p.currency().equals(c.currency())) {
                    return Optional.of(refundFailed(op, c.refundAttemptId(), AMOUNT_MISMATCH, p.status(), p.version()));
                }
                if (repository.findAttempt(c.refundAttemptId()).isPresent()) {
                    // This attempt already ran (and failed): a retry needs a fresh refundAttemptId (§5.3).
                    return Optional.of(refundFailed(op, c.refundAttemptId(), PaymentStatus.REFUND_FAILED.name(),
                            p.status(), p.version()));
                }
                repository.transition(p, PaymentStatus.REFUND_PENDING, null);
                repository.insertAttempt(c.refundAttemptId(), p.id(), op.orderId(), p.amount(), op.generation(),
                        op.sagaId(), op.step(), op.operationKey(), properties.simulation().refundDelay());
                repository.operation(UuidV7.generate(clock), p.id(), "REFUND_START", c.refundAttemptId(),
                        op.generation(), "REFUND_PENDING");
                meters.counter("payment_outcomes", "operation", "refund", "status", "started").increment();
                return Optional.empty(); // replied by the RefundCompleter when the attempt settles
            }
            case REFUND_PENDING -> {
                // Reattach: the pending attempt answers when it completes; never a second refund (F32).
                RefundAttempt pending = repository.pendingAttempt(p.id()).orElseThrow();
                if (pending.sagaGeneration() < op.generation()) {
                    // The attempt was started by a generation the order has since been fenced past, and
                    // it is frozen (completeRefund). The accepted generation adopts it: the same refund
                    // completes and answers this command (§5.3: resumed, never replaced).
                    repository.adoptAttempt(pending.id(), op.generation(), op.sagaId(), op.step(), op.operationKey());
                    repository.operation(UuidV7.generate(clock), p.id(), "REFUND_ADOPT", pending.id(), op.generation(),
                            "REFUND_PENDING");
                    meters.counter("payment_outcomes", "operation", "refund", "status", "adopted").increment();
                    log.info("RefundPayment {} for order {} adopted pending attempt {} from generation {}",
                            c.refundAttemptId(), op.orderId(), pending.id(), pending.sagaGeneration());
                } else {
                    log.info("RefundPayment {} for order {} reattached to pending attempt {}", c.refundAttemptId(),
                            op.orderId(), pending.id());
                }
                return Optional.empty();
            }
            case REFUNDED -> {
                Reply reply = emit(op.orderId(), envelope, PaymentContracts.REFUNDED, new PaymentRefunded(op.orderId(),
                        op.sagaId(), op.step(), op.generation(), op.operationKey(), c.refundAttemptId()));
                record(op, reply, reply.type(), null, p.status().name(), p.version());
                return Optional.of(reply);
            }
            default -> {
                return Optional.of(refundFailed(op, c.refundAttemptId(), NOT_CAPTURED, p.status(), p.version()));
            }
        }
    }

    private Reply refundFailed(Operation op, UUID attemptId, String reason, PaymentStatus state, long version) {
        Reply reply = emit(op.orderId(), op.envelope(), PaymentContracts.REFUND_FAILED, new PaymentRefundFailed(
                op.orderId(), op.sagaId(), op.step(), op.generation(), op.operationKey(), attemptId, reason));
        record(op, reply, reply.type(), reason, state == null ? null : state.name(), version);
        return reply;
    }

    // ---- refund completion and authorization expiry (scheduler, own transaction) ------------

    /**
     * Settles a due refund attempt: locks fence, payment, then the attempt; applies the simulation
     * rule; writes the receipt under the identity of the command that owns the attempt, and the reply.
     *
     * <p>An attempt is settled only by the order's accepted generation (§4.6). If a successor fence
     * has moved past the attempt's generation, the attempt is left pending and unchanged: the
     * successor saw {@code REFUND_PENDING} in its fence snapshot and re-issues {@code RefundPayment},
     * which adopts the attempt; until then nothing of the old generation changes the payment.
     */
    public void completeRefund(UUID attemptId) {
        RefundAttempt peek = repository.findAttempt(attemptId).orElse(null);
        if (peek == null || !"PENDING".equals(peek.status())) {
            return;
        }
        long accepted = repository.lockFence(peek.orderId()).map(Fence::acceptedGeneration).orElse(0L);
        Payment p = repository.lockPayment(peek.orderId()).orElseThrow();
        RefundAttempt attempt = repository.lockAttempt(attemptId).orElseThrow();
        if (!"PENDING".equals(attempt.status()) || p.status() != PaymentStatus.REFUND_PENDING) {
            return;
        }
        if (attempt.sagaGeneration() != accepted) {
            log.warn("Refund attempt {} for order {} is held: generation {}, accepted {}; awaiting adoption",
                    attemptId, attempt.orderId(), attempt.sagaGeneration(), accepted);
            meters.counter("payment_outcomes", "operation", "refund", "status", "held_by_fence").increment();
            return;
        }
        Optional<String> failure = rules.refundFailure(attempt.amount());
        PaymentStatus target = failure.isPresent() ? PaymentStatus.REFUND_FAILED : PaymentStatus.REFUNDED;
        long version = repository.transition(p, target, failure.orElse(null));
        repository.completeAttempt(attemptId, failure.isEmpty(), failure.orElse(null));
        repository.operation(UuidV7.generate(clock), p.id(), failure.isPresent() ? "REFUND_FAIL" : "REFUND", attemptId,
                attempt.sagaGeneration(), target.name());
        meters.counter("payment_outcomes", "operation", "refund", "status", failure.isPresent() ? "failed" : "refunded").increment();
        UUID orderId = attempt.orderId();
        Reply reply = failure.isPresent()
                ? reply(orderId, PaymentContracts.REFUND_FAILED, new PaymentRefundFailed(orderId, attempt.sagaId(),
                        attempt.step(), attempt.sagaGeneration(), attempt.operationKey(), attemptId, failure.get()))
                : reply(orderId, PaymentContracts.REFUNDED, new PaymentRefunded(orderId, attempt.sagaId(),
                        attempt.step(), attempt.sagaGeneration(), attempt.operationKey(), attemptId));
        repository.insertReceiptIfAbsent(new Receipt(UuidV7.generate(clock), orderId, attempt.sagaGeneration(),
                attempt.sagaId(), attempt.step(), attempt.operationKey(), "RefundPayment", reply.type(),
                failure.orElse(null), target.name(), version, reply.type(), json.writeValueAsString(reply.payload()),
                null));
    }

    /** Expires one locked AUTHORIZED payment whose window has passed (the sweeper's entry point). */
    public void expireAuthorization(Payment locked) {
        expire(locked, locked.acceptedGeneration());
    }

    private long expire(Payment payment, long generation) {
        long version = repository.transition(payment, PaymentStatus.EXPIRED, AUTHORIZATION_EXPIRED);
        repository.operation(UuidV7.generate(clock), payment.id(), "EXPIRE", null, generation, "EXPIRED");
        meters.counter("payment_authorizations_expired").increment();
        return version;
    }

    // ---- shared steps -----------------------------------------------------------------------

    /**
     * Locks the fence and settles the command if it is stale or already recorded. Returns empty when
     * the command must be applied, otherwise the (possibly absent) reply already written.
     */
    private Optional<Optional<Reply>> admit(Operation op) {
        long accepted = repository.lockFence(op.orderId()).map(Fence::acceptedGeneration).orElse(0L);
        if (accepted != op.generation()) {
            log.warn("Stale {} for order {} rejected: generation {}, accepted {}", op.commandType(), op.orderId(),
                    op.generation(), accepted);
            meters.counter("stale_saga_commands_rejected", "participant", PARTICIPANT, "command", op.commandType())
                    .increment();
            Reply reply = emit(op.orderId(), op.envelope(), PaymentContracts.STALE_COMMAND_REJECTED,
                    new StaleSagaCommandRejected(PARTICIPANT, op.orderId(), op.sagaId(), op.step(), op.generation(),
                            op.operationKey(), op.commandType(), accepted));
            // As Inventory (ADR-0006): a receipt only for a generation the order has moved past, and an
            // earlier definitive receipt of this exact operation is kept.
            if (op.generation() < accepted) {
                Optional<Payment> payment = repository.findPayment(op.orderId());
                repository.insertReceiptIfAbsent(receipt(op, reply, reply.type(), STALE_GENERATION,
                        payment.map(p -> p.status().name()).orElse(null), payment.map(Payment::version).orElse(0L)));
            }
            return Optional.of(Optional.of(reply));
        }
        Optional<Receipt> receipt = repository.findReceipt(op.orderId(), op.generation(), op.sagaId(), op.step(),
                op.operationKey(), op.commandType());
        if (receipt.isPresent()) {
            meters.counter("payment_commands_reissued", "command", op.commandType()).increment();
            Receipt r = receipt.get();
            return Optional.of(r.replyType() == null ? Optional.empty() : Optional.of(replay(op, r)));
        }
        return Optional.empty();
    }

    /** Re-emits a recorded reply verbatim as a new message (§6.3: a lost reply is recovered). */
    private Reply replay(Operation op, Receipt receipt) {
        MessageContract<?> contract = REPLIES.get(receipt.replyType());
        if (contract == null) {
            throw new IllegalStateException("Receipt " + receipt.id() + " has unknown reply " + receipt.replyType());
        }
        return emit(op.orderId(), op.envelope(), contract, json.readValue(receipt.replyPayload(),
                contract.payloadType()));
    }

    private void record(Operation op, Reply reply, String outcome, String reason, String state, long version) {
        repository.insertReceipt(receipt(op, reply, outcome, reason, state, version));
    }

    private Receipt receipt(Operation op, Reply reply, String outcome, String reason, String state, long version) {
        return new Receipt(UuidV7.generate(clock), op.orderId(), op.generation(), op.sagaId(), op.step(),
                op.operationKey(), op.commandType(), outcome, reason, state, version,
                reply == null ? null : reply.type(), reply == null ? null : json.writeValueAsString(reply.payload()),
                null);
    }

    @SuppressWarnings("unchecked")
    private <T> Reply emit(UUID orderId, MessageEnvelope<?> cause, MessageContract<T> contract, Object payload) {
        outbox.append(contract, PaymentContracts.REPLY_AGGREGATE, orderId.toString(), (T) payload,
                cause.correlationId(), cause.messageId());
        return new Reply(contract, payload);
    }

    /** A reply with no causing message (the refund completer): correlated by the order. */
    @SuppressWarnings("unchecked")
    private <T> Reply reply(UUID orderId, MessageContract<T> contract, Object payload) {
        outbox.append(contract, PaymentContracts.REPLY_AGGREGATE, orderId.toString(), (T) payload, orderId, null);
        return new Reply(contract, payload);
    }
}
