package com.dcp.inventory.command;

import com.dcp.events.MessageContract;
import com.dcp.events.MessageEnvelope;
import com.dcp.events.inventory.InventoryContracts;
import com.dcp.events.inventory.InventoryMessages.CommitInventory;
import com.dcp.events.inventory.InventoryMessages.FenceOrder;
import com.dcp.events.inventory.InventoryMessages.InventoryCommitFailed;
import com.dcp.events.inventory.InventoryMessages.InventoryCommitted;
import com.dcp.events.inventory.InventoryMessages.InventoryReleased;
import com.dcp.events.inventory.InventoryMessages.InventoryReservationFailed;
import com.dcp.events.inventory.InventoryMessages.InventoryReserved;
import com.dcp.events.inventory.InventoryMessages.InventoryRestocked;
import com.dcp.events.inventory.InventoryMessages.InventorySnapshot;
import com.dcp.events.inventory.InventoryMessages.Line;
import com.dcp.events.inventory.InventoryMessages.LineFailure;
import com.dcp.events.inventory.InventoryMessages.OrderFenceRejected;
import com.dcp.events.inventory.InventoryMessages.OrderFenced;
import com.dcp.events.inventory.InventoryMessages.ReleaseInventory;
import com.dcp.events.inventory.InventoryMessages.ReserveInventory;
import com.dcp.events.inventory.InventoryMessages.RestockInventory;
import com.dcp.events.inventory.InventoryMessages.StaleSagaCommandRejected;
import com.dcp.inventory.command.InventoryRepository.Fence;
import com.dcp.inventory.command.InventoryRepository.Receipt;
import com.dcp.inventory.command.InventoryRepository.Reservation;
import com.dcp.inventory.config.InventoryProperties;
import com.dcp.inventory.domain.Availability;
import com.dcp.inventory.domain.FenceDecision;
import com.dcp.inventory.domain.LeaseRules;
import com.dcp.inventory.domain.ReservationStatus;
import com.dcp.inventory.domain.StockLevel;
import com.dcp.messaging.inbox.PermanentMessageException;
import com.dcp.messaging.outbox.OutboxWriter;
import com.dcp.web.id.UuidV7;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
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
 * The inventory side of the saga protocol (PROJECT_SPEC.md §4.4, §6.2.5, §6.3). Every handler runs
 * inside the consumer's transaction (the {@code processed_message} insert, the effect, the receipt
 * and the reply outbox row commit together) and starts by locking the order's fence row:
 *
 * <ul>
 *   <li>a fence advances the accepted generation by exactly one, or is answered idempotently;</li>
 *   <li>a business command whose generation is not the accepted one is rejected with
 *       {@code StaleSagaCommandRejected} and changes nothing (F36, F37);</li>
 *   <li>a business command already recorded under its operation key re-emits the recorded reply
 *       (F16);</li>
 *   <li>otherwise the effect is applied and an immutable receipt is written (§6.8.3.1).</li>
 * </ul>
 *
 * Because fences and business commands serialize on the same row lock, an old-generation command
 * either commits before the fence (and the fence snapshot shows its effect) or is rejected.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
public class InventoryCommandService {

    public static final String PARTICIPANT = "inventory-service";
    public static final String RESERVATION_NOT_FOUND = "RESERVATION_NOT_FOUND";
    public static final String RESERVATION_EXPIRED = "RESERVATION_EXPIRED";
    public static final String RESERVATION_RELEASED = "RESERVATION_RELEASED";
    public static final String ORDER_RELEASED = "ORDER_RELEASED";
    public static final String RESERVATION_EXISTS = "RESERVATION_EXISTS";
    public static final String INVALID_LINES = "INVALID_LINES";
    /** Receipt outcome of a release/restock that contradicts the reservation: no reply (§6.8.4 C3). */
    public static final String REFUSED = "REFUSED";
    /** Receipt reason of a command whose generation is not the accepted one. */
    public static final String STALE_GENERATION = "STALE_GENERATION";

    private static final Logger log = LoggerFactory.getLogger(InventoryCommandService.class);
    private static final Map<String, MessageContract<?>> REPLIES = Stream.of(InventoryContracts.RESERVED,
                    InventoryContracts.RESERVATION_FAILED, InventoryContracts.COMMITTED,
                    InventoryContracts.COMMIT_FAILED, InventoryContracts.RELEASED, InventoryContracts.RESTOCKED)
            .collect(Collectors.toMap(MessageContract::messageType, Function.identity()));

    private final InventoryRepository repository;
    private final OutboxWriter outbox;
    private final InventoryProperties properties;
    private final JsonMapper json;
    private final Clock clock;
    private final MeterRegistry meters;

    public InventoryCommandService(InventoryRepository repository, OutboxWriter outbox,
                                   InventoryProperties properties, JsonMapper json, Clock clock,
                                   MeterRegistry meters) {
        this.repository = repository;
        this.outbox = outbox;
        this.properties = properties;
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
            meters.counter("inventory_fences", "outcome", "accepted").increment();
            return fenced(envelope, 1);
        }
        if (fence.isEmpty()) {
            fence = repository.lockFence(orderId); // a concurrent first fence may have created it
        }
        long current = fence.map(Fence::acceptedGeneration).orElse(0L);
        FenceDecision decision = FenceDecision.decide(current, fence.map(Fence::lastControlOperationId).orElse(null),
                command.expectedPreviousGeneration(), command.newGeneration(), command.controlOperationId());
        meters.counter("inventory_fences", "outcome", decision.kind().name().toLowerCase()).increment();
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
                yield emit(orderId, envelope, InventoryContracts.ORDER_FENCE_REJECTED,
                        new OrderFenceRejected(PARTICIPANT, orderId, command.controlOperationId(), command.sagaId(),
                                command.caseId(), command.step(), decision.reason(), current));
            }
        };
    }

    private Reply fenced(MessageEnvelope<FenceOrder> envelope, long generation) {
        FenceOrder command = envelope.payload();
        return emit(command.orderId(), envelope, InventoryContracts.ORDER_FENCED,
                new OrderFenced(PARTICIPANT, command.orderId(), command.controlOperationId(), command.sagaId(),
                        command.caseId(), command.step(), generation, snapshot(command.orderId())));
    }

    /** The participant snapshot (§6.3, §6.8.3.1): generation, reservation and recent receipts. */
    public InventorySnapshot snapshot(UUID orderId) {
        Optional<Fence> fence = repository.findFence(orderId);
        var reservation = repository.findReservation(orderId).map(r -> new com.dcp.events.inventory.InventoryMessages
                .ReservationState(r.id(), r.status().name(), r.version(), r.acceptedGeneration(), r.leaseExpiresAt(),
                repository.lines(r.id()))).orElse(null);
        var receipts = repository.recentReceipts(orderId, properties.receiptHistory()).stream()
                .map(r -> new com.dcp.events.inventory.InventoryMessages.Receipt(r.id(), r.sagaGeneration(),
                        r.sagaId(), r.step(), r.operationKey(), r.commandType(), r.outcome(), r.reason(),
                        r.resultingState(), r.participantVersion(), r.completedAt()))
                .toList();
        return new InventorySnapshot(orderId, fence.map(Fence::acceptedGeneration).orElse(0L),
                fence.map(Fence::lastControlOperationId).orElse(null), reservation, receipts);
    }

    // ---- business commands ------------------------------------------------------------------

    /** Identity of one saga command (§6.3); echoed in replies and keys its receipt. */
    private record Operation(UUID orderId, UUID sagaId, String step, long generation, String operationKey,
                             String commandType, MessageEnvelope<?> envelope) {

        Operation {
            if (orderId == null || sagaId == null || step == null || step.isBlank() || operationKey == null
                    || operationKey.isBlank() || operationKey.length() > 200 || generation < 1) {
                throw new PermanentMessageException(commandType + " needs orderId, sagaId, step, operationKey "
                        + "and a generation >= 1");
            }
        }
    }

    public Optional<Reply> reserve(MessageEnvelope<ReserveInventory> envelope) {
        ReserveInventory c = envelope.payload();
        Operation op = new Operation(c.orderId(), c.sagaId(), c.step(), c.sagaGeneration(), c.operationKey(),
                "ReserveInventory", envelope);
        Optional<Optional<Reply>> settled = admit(op);
        if (settled.isPresent()) {
            return settled.get();
        }
        Instant now = repository.now();
        Optional<Reservation> existing = repository.lockReservation(op.orderId());
        if (existing.isPresent()) {
            Reservation r = existing.get();
            if (r.status() == ReservationStatus.RELEASED && repository.lines(r.id()).isEmpty()) {
                return Optional.of(reserveFailed(op, ORDER_RELEASED, List.of(), r));
            }
            // The same operation was answered by admit() from its exact receipt. Any other operation
            // finds the order's one reservation taken: it never inherits another operation's reply.
            return Optional.of(reserveFailed(op, RESERVATION_EXISTS, List.of(), r));
        }

        UUID reservationId = UuidV7.generate(clock);
        if (!Availability.validLines(c.lines())) {
            return Optional.of(failNewReservation(op, reservationId, INVALID_LINES, List.of(), List.of()));
        }
        List<Line> lines = Availability.sorted(c.lines());
        Optional<String> leaseProblem = LeaseRules.validate(c.leaseExpiresAt(), now, properties.maxLease());
        if (leaseProblem.isPresent()) {
            return Optional.of(failNewReservation(op, reservationId, leaseProblem.get(), lines, List.of()));
        }
        Map<String, StockLevel> stock = repository.lockStock(lines.stream().map(Line::sku).toList());
        List<LineFailure> failures = Availability.check(lines, stock);
        if (!failures.isEmpty()) {
            return Optional.of(failNewReservation(op, reservationId, Availability.reason(failures), lines, failures));
        }
        // All lines available: reserve every line, or nothing (any database error rolls back all of it).
        repository.insertReservation(reservationId, op.orderId(), ReservationStatus.RESERVED, op.generation(),
                c.leaseExpiresAt(), null);
        repository.insertLines(reservationId, lines, Map.of());
        for (Line line : lines) {
            repository.move(line.sku(), "RESERVE", 0, line.quantity(), op.orderId(), reservationId, null);
        }
        meters.counter("inventory_reservations", "outcome", "reserved").increment();
        Reply reply = emit(op.orderId(), envelope, InventoryContracts.RESERVED, new InventoryReserved(op.orderId(),
                op.sagaId(), op.step(), op.generation(), op.operationKey(), reservationId, c.leaseExpiresAt(), lines));
        record(op, reply, reply.type(), null, ReservationStatus.RESERVED.name(), 0);
        return Optional.of(reply);
    }

    private Reply failNewReservation(Operation op, UUID reservationId, String reason, List<Line> lines,
                                     List<LineFailure> failures) {
        meters.counter("inventory_reservation_failures", "reason", reason).increment();
        repository.insertReservation(reservationId, op.orderId(), ReservationStatus.FAILED, op.generation(), null,
                reason);
        repository.insertLines(reservationId, lines,
                failures.stream().collect(Collectors.toMap(LineFailure::sku, Function.identity())));
        Reply reply = emit(op.orderId(), op.envelope(), InventoryContracts.RESERVATION_FAILED,
                new InventoryReservationFailed(op.orderId(), op.sagaId(), op.step(), op.generation(),
                        op.operationKey(), reason, failures));
        record(op, reply, reply.type(), reason, ReservationStatus.FAILED.name(), 0);
        return reply;
    }

    private Reply reserveFailed(Operation op, String reason, List<LineFailure> failures, Reservation existing) {
        meters.counter("inventory_reservation_failures", "reason", reason).increment();
        Reply reply = emit(op.orderId(), op.envelope(), InventoryContracts.RESERVATION_FAILED,
                new InventoryReservationFailed(op.orderId(), op.sagaId(), op.step(), op.generation(),
                        op.operationKey(), reason, failures));
        record(op, reply, reply.type(), reason, existing.status().name(), existing.version());
        return reply;
    }

    public Optional<Reply> commit(MessageEnvelope<CommitInventory> envelope) {
        CommitInventory c = envelope.payload();
        Operation op = new Operation(c.orderId(), c.sagaId(), c.step(), c.sagaGeneration(), c.operationKey(),
                "CommitInventory", envelope);
        Optional<Optional<Reply>> settled = admit(op);
        if (settled.isPresent()) {
            return settled.get();
        }
        Instant now = repository.now();
        Optional<Reservation> found = repository.lockReservation(op.orderId());
        if (found.isEmpty()) {
            return Optional.of(commitFailed(op, RESERVATION_NOT_FOUND, null, 0));
        }
        Reservation r = found.get();
        return Optional.of(switch (r.status()) {
            case RESERVED -> {
                List<Line> lines = repository.lines(r.id());
                if (!r.leaseExpiresAt().isAfter(now)) {
                    // The lease has passed by database time: the reservation is expired, whether or not
                    // the sweeper got to it first (§6.5).
                    long version = expire(r, lines);
                    yield commitFailed(op, RESERVATION_EXPIRED, ReservationStatus.EXPIRED, version);
                }
                for (Line line : lines) {
                    repository.move(line.sku(), "COMMIT", -line.quantity(), -line.quantity(), op.orderId(), r.id(),
                            null);
                }
                long version = repository.transition(r, r.status().commit());
                yield committed(op, r.id(), version);
            }
            case COMMITTED -> committed(op, r.id(), r.version());
            case EXPIRED -> commitFailed(op, RESERVATION_EXPIRED, r.status(), r.version());
            case RELEASED, RESTOCKED -> commitFailed(op, RESERVATION_RELEASED, r.status(), r.version());
            case FAILED -> commitFailed(op, RESERVATION_NOT_FOUND, r.status(), r.version());
        });
    }

    private Reply committed(Operation op, UUID reservationId, long version) {
        Reply reply = emit(op.orderId(), op.envelope(), InventoryContracts.COMMITTED, new InventoryCommitted(
                op.orderId(), op.sagaId(), op.step(), op.generation(), op.operationKey(), reservationId));
        record(op, reply, reply.type(), null, ReservationStatus.COMMITTED.name(), version);
        return reply;
    }

    private Reply commitFailed(Operation op, String reason, ReservationStatus state, long version) {
        Reply reply = emit(op.orderId(), op.envelope(), InventoryContracts.COMMIT_FAILED, new InventoryCommitFailed(
                op.orderId(), op.sagaId(), op.step(), op.generation(), op.operationKey(), reason));
        record(op, reply, reply.type(), reason, state == null ? null : state.name(), version);
        return reply;
    }

    public Optional<Reply> release(MessageEnvelope<ReleaseInventory> envelope) {
        ReleaseInventory c = envelope.payload();
        Operation op = new Operation(c.orderId(), c.sagaId(), c.step(), c.sagaGeneration(), c.operationKey(),
                "ReleaseInventory", envelope);
        Optional<Optional<Reply>> settled = admit(op);
        if (settled.isPresent()) {
            return settled.get();
        }
        Optional<Reservation> found = repository.lockReservation(op.orderId());
        if (found.isEmpty()) {
            // Tombstone: a late ReserveInventory for this order is refused with ORDER_RELEASED.
            repository.insertReservation(UuidV7.generate(clock), op.orderId(), ReservationStatus.RELEASED,
                    op.generation(), null, null);
            return Optional.of(released(op, ReservationStatus.RELEASED, 0));
        }
        Reservation r = found.get();
        if (r.status() == ReservationStatus.RESERVED) {
            for (Line line : repository.lines(r.id())) {
                repository.move(line.sku(), "RELEASE", 0, -line.quantity(), op.orderId(), r.id(), null);
            }
            return Optional.of(released(op, r.status().release(), repository.transition(r, r.status().release())));
        }
        if (r.status().releaseIsNoOp()) {
            return Optional.of(released(op, r.status(), r.version()));
        }
        return refuse(op, r, "committed stock is returned only by RestockInventory");
    }

    private Reply released(Operation op, ReservationStatus state, long version) {
        Reply reply = emit(op.orderId(), op.envelope(), InventoryContracts.RELEASED, new InventoryReleased(
                op.orderId(), op.sagaId(), op.step(), op.generation(), op.operationKey(), state.name()));
        record(op, reply, reply.type(), null, state.name(), version);
        return reply;
    }

    public Optional<Reply> restock(MessageEnvelope<RestockInventory> envelope) {
        RestockInventory c = envelope.payload();
        Operation op = new Operation(c.orderId(), c.sagaId(), c.step(), c.sagaGeneration(), c.operationKey(),
                "RestockInventory", envelope);
        Optional<Optional<Reply>> settled = admit(op);
        if (settled.isPresent()) {
            return settled.get();
        }
        Optional<Reservation> found = repository.lockReservation(op.orderId());
        if (found.isEmpty()) {
            return refuse(op, null, "no reservation to restock");
        }
        Reservation r = found.get();
        long version;
        if (r.status() == ReservationStatus.COMMITTED) {
            for (Line line : repository.lines(r.id())) {
                repository.move(line.sku(), "RESTOCK", line.quantity(), 0, op.orderId(), r.id(), null);
            }
            version = repository.transition(r, r.status().restock());
        } else if (r.status() == ReservationStatus.RESTOCKED) {
            version = r.version();
        } else {
            return refuse(op, r, "only a committed reservation can be restocked");
        }
        Reply reply = emit(op.orderId(), envelope, InventoryContracts.RESTOCKED, new InventoryRestocked(op.orderId(),
                op.sagaId(), op.step(), op.generation(), op.operationKey(), r.id()));
        record(op, reply, reply.type(), null, ReservationStatus.RESTOCKED.name(), version);
        return Optional.of(reply);
    }

    /**
     * A compensation that contradicts the reservation's state (release of committed stock, restock
     * of stock never committed). Nothing changes and no success is claimed; the receipt records the
     * refusal, and the saga's status query and reconciliation see the conflict (§6.8.4 C3, F33).
     */
    private Optional<Reply> refuse(Operation op, Reservation r, String why) {
        log.warn("{} for order {} refused: {} (reservation {})", op.commandType(), op.orderId(), why,
                r == null ? "absent" : r.status());
        meters.counter("inventory_commands_refused", "command", op.commandType()).increment();
        record(op, null, REFUSED, r == null ? RESERVATION_NOT_FOUND : r.status().name(),
                r == null ? null : r.status().name(), r == null ? 0 : r.version());
        return Optional.empty();
    }

    // ---- lease expiry -----------------------------------------------------------------------

    /** Expires a locked RESERVED reservation: returns its reserved units. Returns the new version. */
    long expire(Reservation reservation, List<Line> sortedLines) {
        for (Line line : sortedLines) {
            repository.move(line.sku(), "EXPIRE", 0, -line.quantity(), reservation.orderId(), reservation.id(), null);
        }
        return markExpired(reservation);
    }

    /** The EXPIRED transition once the reserved units have been returned. Returns the new version. */
    long markExpired(Reservation reservation) {
        meters.counter("inventory_reservations_expired").increment();
        return repository.transition(reservation, reservation.status().expire());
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
            Reply reply = emit(op.orderId(), op.envelope(), InventoryContracts.STALE_COMMAND_REJECTED,
                    new StaleSagaCommandRejected(PARTICIPANT, op.orderId(), op.sagaId(), op.step(), op.generation(),
                            op.operationKey(), op.commandType(), accepted));
            // An immutable receipt of the rejection (§6.8.3.1), for a generation the order has moved
            // past (it can never become current again). If this exact operation already has a
            // receipt (it succeeded before the fence and is now redelivered), that definitive outcome
            // is kept. A generation ahead of the accepted one is a protocol violation (commands follow
            // their fence); it is rejected without a receipt, so it cannot shadow that generation later.
            if (op.generation() < accepted) {
                Optional<Reservation> reservation = repository.findReservation(op.orderId());
                recordIfAbsent(op, reply, reply.type(), STALE_GENERATION,
                        reservation.map(r -> r.status().name()).orElse(null),
                        reservation.map(Reservation::version).orElse(0L));
            }
            return Optional.of(Optional.of(reply));
        }
        Optional<Receipt> receipt = repository.findReceipt(op.orderId(), op.generation(), op.sagaId(), op.step(),
                op.operationKey(), op.commandType());
        if (receipt.isPresent()) {
            meters.counter("inventory_commands_reissued", "command", op.commandType()).increment();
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

    private void recordIfAbsent(Operation op, Reply reply, String outcome, String reason, String state,
                                long version) {
        repository.insertReceiptIfAbsent(receipt(op, reply, outcome, reason, state, version));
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
        outbox.append(contract, InventoryContracts.REPLY_AGGREGATE, orderId.toString(), (T) payload,
                cause.correlationId(), cause.messageId());
        return new Reply(contract, payload);
    }
}
