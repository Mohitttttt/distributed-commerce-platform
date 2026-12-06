package com.dcp.inventory;

import static org.assertj.core.api.Assertions.assertThat;

import com.dcp.events.inventory.InventoryMessages.InventoryCommitFailed;
import com.dcp.events.inventory.InventoryMessages.InventoryReleased;
import com.dcp.events.inventory.InventoryMessages.InventoryReservationFailed;
import com.dcp.events.inventory.InventoryMessages.InventoryReserved;
import com.dcp.events.inventory.InventoryMessages.Line;
import com.dcp.events.inventory.InventoryMessages.LineFailure;
import com.dcp.events.inventory.InventoryMessages.OrderFenceRejected;
import com.dcp.events.inventory.InventoryMessages.OrderFenced;
import com.dcp.events.inventory.InventoryMessages.StaleSagaCommandRejected;
import com.dcp.inventory.command.Reply;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Command semantics of PROJECT_SPEC.md §4.4 and §6.3 against PostgreSQL: reservation (all or
 * nothing), commit, release, restock, tombstones, stale generations, re-issued commands and the
 * fence protocol. Each handler is called as the consumer calls it, inside one transaction.
 */
class InventoryCommandsIT extends AbstractInventoryIT {

    @Test
    void reserveCommitAndRestock() {
        String a = stock(10);
        String b = stock(5);
        Saga saga = placement();

        Reply reserved = saga.reserve(leaseInSeconds(600), new Line(b, 2), new Line(a, 3)).orElseThrow();
        assertThat(reserved.type()).isEqualTo("InventoryReserved");
        assertThat(reserved.payloadAs(InventoryReserved.class).lines()).extracting(Line::sku).containsExactly(
                List.of(a, b).stream().sorted().toArray(String[]::new));
        assertThat(reserved(a)).isEqualTo(3);
        assertThat(reserved(b)).isEqualTo(2);

        assertThat(saga.commit().orElseThrow().type()).isEqualTo("InventoryCommitted");
        assertThat(onHand(a)).isEqualTo(7);
        assertThat(reserved(a)).isZero();
        assertThat(reservationStatus(saga.orderId)).contains("COMMITTED");

        Saga refund = new Saga(saga.orderId, 2);
        refund.fence();
        assertThat(refund.restock().orElseThrow().type()).isEqualTo("InventoryRestocked");
        assertThat(onHand(a)).isEqualTo(10);
        assertThat(onHand(b)).isEqualTo(5);
        assertThat(reservationStatus(saga.orderId)).contains("RESTOCKED");
        assertThat(refund.restock().orElseThrow().type()).as("restock is idempotent").isEqualTo("InventoryRestocked");
        assertThat(onHand(a)).isEqualTo(10);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM stock_movement WHERE sku = ?", Integer.class, a))
                .as("reserve, commit, restock").isEqualTo(3);
    }

    @Test
    void anInsufficientLineReservesNothingAndRecordsTheFailure() {
        String a = stock(10);
        String b = stock(1);
        Saga saga = placement();

        Reply reply = saga.reserve(leaseInSeconds(600), new Line(a, 3), new Line(b, 2)).orElseThrow();

        InventoryReservationFailed failed = reply.payloadAs(InventoryReservationFailed.class);
        assertThat(failed.reason()).isEqualTo("INSUFFICIENT_STOCK");
        assertThat(failed.lineFailures()).containsExactly(new LineFailure(b, 2, 1, "INSUFFICIENT_STOCK"));
        assertThat(reserved(a)).as("no partial reservation").isZero();
        assertThat(reservationStatus(saga.orderId)).contains("FAILED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservation_line rl JOIN reservation r "
                + "ON r.id = rl.reservation_id WHERE r.order_id = ?", Integer.class, saga.orderId))
                .as("attempted lines are kept").isEqualTo(2);
        assertThat(saga.commit().orElseThrow().payloadAs(InventoryCommitFailed.class).reason())
                .isEqualTo("RESERVATION_NOT_FOUND");
    }

    @Test
    void unknownSkusInvalidLinesAndInvalidLeasesFail() {
        String a = stock(10);
        assertThat(reason(placement().reserve(leaseInSeconds(600), new Line("NO-SUCH-SKU", 1), new Line(a, 1))))
                .isEqualTo("UNKNOWN_SKU");
        assertThat(reason(placement().reserve(leaseInSeconds(600), new Line(a, 1), new Line(a, 2))))
                .isEqualTo("INVALID_LINES");
        assertThat(reason(placement().reserve(leaseInSeconds(-1), new Line(a, 1)))).isEqualTo("INVALID_LEASE");
        assertThat(reason(placement().reserve(leaseInSeconds(2 * 3600), new Line(a, 1)))).isEqualTo("INVALID_LEASE");
        assertThat(reserved(a)).isZero();
    }

    @Test
    void releaseReturnsReservedStockAndRepeatsAsANoOp() {
        String a = stock(4);
        Saga saga = placement();
        saga.reserve(leaseInSeconds(600), new Line(a, 4));
        Saga cancel = new Saga(saga.orderId, 2);
        cancel.fence();

        assertThat(cancel.release().orElseThrow().payloadAs(InventoryReleased.class).resultingStatus())
                .isEqualTo("RELEASED");
        assertThat(reserved(a)).isZero();
        assertThat(cancel.release().orElseThrow().type()).isEqualTo("InventoryReleased");
        assertThat(reserved(a)).isZero();
        assertThat(onHand(a)).isEqualTo(4);
    }

    @Test
    void releasingAnUnknownOrderLeavesATombstoneThatRefusesALateReservation() {
        String a = stock(5);
        Saga saga = placement();

        assertThat(saga.release().orElseThrow().payloadAs(InventoryReleased.class).resultingStatus())
                .isEqualTo("RELEASED");
        assertThat(reservationStatus(saga.orderId)).contains("RELEASED");

        Reply late = saga.reserve("late-reserve", leaseInSeconds(600), List.of(new Line(a, 1))).orElseThrow();
        assertThat(late.payloadAs(InventoryReservationFailed.class).reason()).isEqualTo("ORDER_RELEASED");
        assertThat(reserved(a)).isZero();
    }

    @Test
    void committedStockIsNeverReleased() {
        String a = stock(3);
        Saga saga = placement();
        saga.reserve(leaseInSeconds(600), new Line(a, 2));
        saga.commit();
        Saga cancel = new Saga(saga.orderId, 2);
        cancel.fence();

        assertThat(cancel.release()).as("no success is claimed").isEmpty();
        assertThat(cancel.release()).as("re-issue: same refusal").isEmpty();
        assertThat(reservationStatus(saga.orderId)).contains("COMMITTED");
        assertThat(onHand(a)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT outcome FROM participant_operation_receipt WHERE order_id = ? "
                + "AND command_type = 'ReleaseInventory'", String.class, saga.orderId)).isEqualTo("REFUSED");
    }

    @Test
    void aCommitAfterTheLeasePassedExpiresTheReservation() {
        String a = stock(3);
        Saga saga = placement();
        saga.reserve(leaseInSeconds(600), new Line(a, 3));
        leasePassed(saga.orderId);

        Reply reply = saga.commit().orElseThrow();

        assertThat(reply.payloadAs(InventoryCommitFailed.class).reason()).isEqualTo("RESERVATION_EXPIRED");
        assertThat(reservationStatus(saga.orderId)).contains("EXPIRED");
        assertThat(reserved(a)).isZero();
        assertThat(onHand(a)).isEqualTo(3);
        Saga cancel = new Saga(saga.orderId, 2);
        cancel.fence();
        assertThat(cancel.release().orElseThrow().payloadAs(InventoryReleased.class).resultingStatus())
                .as("release after expiry is a no-op").isEqualTo("EXPIRED");
    }

    @Test
    void aReissuedCommandReEmitsTheRecordedReplyWithoutASecondEffect() {
        String a = stock(5);
        Saga saga = placement();
        Reply first = saga.reserve(leaseInSeconds(600), new Line(a, 2)).orElseThrow();
        Reply again = saga.reserve(leaseInSeconds(900), new Line(a, 4)).orElseThrow();

        assertThat(again.payload()).isEqualTo(first.payload());
        assertThat(reserved(a)).isEqualTo(2);
        assertThat(saga.commit().orElseThrow().type()).isEqualTo("InventoryCommitted");
        assertThat(saga.commit().orElseThrow().type()).isEqualTo("InventoryCommitted");
        assertThat(onHand(a)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_message WHERE aggregate_id = ? "
                + "AND message_type IN ('InventoryReserved', 'InventoryCommitted')", Integer.class,
                saga.orderId.toString())).as("each re-issue is answered").isEqualTo(4);
    }

    @Test
    void staleAndUnfencedCommandsAreRejectedWithoutEffect() {
        String a = stock(5);
        Saga unfenced = new Saga(UUID.randomUUID(), 1);
        StaleSagaCommandRejected rejected = unfenced.reserve(leaseInSeconds(600), new Line(a, 1)).orElseThrow()
                .payloadAs(StaleSagaCommandRejected.class);
        assertThat(rejected.acceptedGeneration()).isZero();
        assertThat(reservationStatus(unfenced.orderId)).isEmpty();

        Saga placement = placement();
        placement.reserve(leaseInSeconds(600), new Line(a, 2));
        new Saga(placement.orderId, 2).fence();

        Reply stale = placement.commit().orElseThrow();
        assertThat(stale.payloadAs(StaleSagaCommandRejected.class).acceptedGeneration()).isEqualTo(2);
        assertThat(placement.release().orElseThrow().type()).isEqualTo("StaleSagaCommandRejected");
        assertThat(reservationStatus(placement.orderId)).contains("RESERVED");
        assertThat(reserved(a)).isEqualTo(2);
        assertThat(onHand(a)).isEqualTo(5);
    }

    @Test
    void aStaleCommandLeavesAReceiptButNeverReplacesAnEarlierOutcome() {
        String a = stock(5);
        Saga placement = placement();
        placement.reserve(leaseInSeconds(600), new Line(a, 2));
        new Saga(placement.orderId, 2).fence();

        // The reserve, redelivered after the fence: rejected, and its original receipt is kept.
        assertThat(placement.reserve(leaseInSeconds(600), new Line(a, 2)).orElseThrow().type())
                .isEqualTo("StaleSagaCommandRejected");
        assertThat(receipts(placement.orderId, "ReserveInventory")).containsExactly("InventoryReserved");

        // A command first seen after the fence: one rejection receipt, however often it is re-issued.
        placement.commit();
        placement.commit();
        assertThat(receipts(placement.orderId, "CommitInventory")).containsExactly("StaleSagaCommandRejected");
        assertThat(jdbc.queryForObject("SELECT reason FROM participant_operation_receipt WHERE order_id = ? "
                + "AND command_type = 'CommitInventory'", String.class, placement.orderId)).isEqualTo("STALE_GENERATION");
        assertThat(reservationStatus(placement.orderId)).contains("RESERVED");
        assertThat(reserved(a)).isEqualTo(2);

        // A generation ahead of the accepted one (a protocol violation) is rejected without a receipt,
        // so it cannot shadow that generation once a fence accepts it.
        Saga ahead = new Saga(placement.orderId, 3);
        assertThat(ahead.commit().orElseThrow().type()).isEqualTo("StaleSagaCommandRejected");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM participant_operation_receipt WHERE order_id = ? "
                + "AND saga_generation = 3", Integer.class, placement.orderId)).isZero();
    }

    @Test
    void anotherOperationNeverInheritsTheReservationsReply() {
        String a = stock(5);
        Saga saga = placement();
        Reply first = saga.reserve("op-a", leaseInSeconds(600), List.of(new Line(a, 2))).orElseThrow();
        assertThat(first.type()).isEqualTo("InventoryReserved");

        Reply other = saga.reserve("op-b", leaseInSeconds(600), List.of(new Line(a, 2))).orElseThrow();

        assertThat(other.payloadAs(InventoryReservationFailed.class).reason()).isEqualTo("RESERVATION_EXISTS");
        assertThat(jdbc.queryForObject("SELECT outcome FROM participant_operation_receipt WHERE order_id = ? "
                + "AND operation_key = 'op-b'", String.class, saga.orderId)).isEqualTo("InventoryReservationFailed");
        assertThat(saga.reserve("op-a", leaseInSeconds(600), List.of(new Line(a, 2))).orElseThrow().payload())
                .as("the exact operation still replays its own reply").isEqualTo(first.payload());
        assertThat(reserved(a)).isEqualTo(2);
    }

    @Test
    void theFenceProtocol() {
        String a = stock(5);
        Saga placement = new Saga(UUID.randomUUID(), 1);
        UUID op1 = UUID.randomUUID();
        OrderFenced first = placement.fenceFrom(0, op1).payloadAs(OrderFenced.class);
        assertThat(first.acceptedGeneration()).isEqualTo(1);
        assertThat(first.snapshot().reservation()).isNull();
        assertThat(placement.fenceFrom(0, op1).payloadAs(OrderFenced.class).acceptedGeneration())
                .as("duplicate fence").isEqualTo(1);
        assertThat(placement.fenceFrom(0, UUID.randomUUID()).payloadAs(OrderFenceRejected.class).reason())
                .isEqualTo("OPERATION_MISMATCH");

        placement.reserve(leaseInSeconds(600), new Line(a, 1));
        Saga successor = new Saga(placement.orderId, 3);
        assertThat(successor.fenceFrom(1, UUID.randomUUID()).payloadAs(OrderFenceRejected.class).reason())
                .as("generations are never skipped").isEqualTo("INVALID_GENERATION");
        assertThat(successor.fenceFrom(2, UUID.randomUUID()).payloadAs(OrderFenceRejected.class))
                .extracting(OrderFenceRejected::reason, OrderFenceRejected::acceptedGeneration)
                .containsExactly("GENERATION_MISMATCH", 1L);

        Saga cancel = new Saga(placement.orderId, 2);
        OrderFenced fenced = cancel.fence().payloadAs(OrderFenced.class);
        assertThat(fenced.acceptedGeneration()).isEqualTo(2);
        assertThat(fenced.snapshot().reservation().status()).isEqualTo("RESERVED");
        assertThat(fenced.snapshot().reservation().acceptedGeneration()).isEqualTo(2);
        assertThat(fenced.snapshot().receipts()).extracting(r -> r.commandType() + "/" + r.outcome())
                .containsExactly("ReserveInventory/InventoryReserved");
    }

    private List<String> receipts(UUID orderId, String commandType) {
        return jdbc.queryForList("SELECT outcome FROM participant_operation_receipt WHERE order_id = ? "
                + "AND command_type = ? ORDER BY completed_at, id", String.class, orderId, commandType);
    }

    private static String reason(Optional<Reply> reply) {
        return reply.orElseThrow().payloadAs(InventoryReservationFailed.class).reason();
    }
}
