package com.dcp.order;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * The placement saga (PROJECT_SPEC.md §6.4, §6.2.5): fence first, then reserve, authorize, commit,
 * capture; definitive failures reject or hand off; replies that do not match the active saga's
 * in-flight step change nothing (F17, F27, R2).
 */
class PlacementSagaIT extends AbstractOrderIT {

    @Test
    void orderCreationFencesBothParticipantsAtGenerationOneBeforeAnyBusinessCommand() {
        UUID orderId = place();

        assertThat(orderStatus(orderId)).isEqualTo("PENDING");
        assertThat(generation(orderId)).isEqualTo(1);
        assertThat(sagas(orderId)).containsExactly("PLACEMENT:RUNNING:1");
        assertThat(commands(orderId)).containsExactlyInAnyOrder("FenceOrder@1", "FenceOrder@1");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM order_generation_event WHERE order_id = ? "
                + "AND previous_generation = 0 AND new_generation = 1", Integer.class, orderId)).isEqualTo(1);

        // One acknowledgement is not enough (§6.2.5): no business command yet.
        Participants p = new Participants(orderId);
        p.inventoryFenced(null);
        assertThat(commands(orderId)).hasSize(2);
        p.paymentFenced(null);
        assertThat(commands(orderId)).containsExactly("FenceOrder@1", "FenceOrder@1", "ReserveInventory@1");
    }

    @Test
    void theHappyPathConfirmsTheOrder() {
        UUID orderId = place();
        Participants p = new Participants(orderId).fenced();

        p.reserved();
        assertThat(orderStatus(orderId)).isEqualTo("INVENTORY_RESERVED");
        p.authorized();
        assertThat(orderStatus(orderId)).isEqualTo("PAYMENT_AUTHORIZED");
        p.committed();
        assertThat(orderStatus(orderId)).isEqualTo("INVENTORY_COMMITTED");
        p.captured();

        assertThat(orderStatus(orderId)).isEqualTo("CONFIRMED");
        assertThat(sagas(orderId)).containsExactly("PLACEMENT:COMPLETED:1");
        assertThat(jdbc.queryForObject("SELECT final_outcome FROM saga_instance WHERE order_id = ?", String.class,
                orderId)).isEqualTo("CONFIRMED");
        assertThat(commands(orderId)).containsExactly("FenceOrder@1", "FenceOrder@1", "ReserveInventory@1",
                "AuthorizePayment@1", "CommitInventory@1", "CapturePayment@1");
        assertThat(events(orderId)).containsExactly("OrderConfirmed");
    }

    @Test
    void theReservationCarriesTheLeaseComputedFromTheOrdersDatabaseCreationTime() {
        UUID orderId = place();
        new Participants(orderId).fenced();

        // R9: lease = created_at + pre-commit-deadline (5 m) + safety-margin (5 m), in database time.
        assertThat(jdbc.queryForObject("SELECT s.lease_expires_at = o.created_at + interval '10 minutes' "
                + "FROM saga_instance s JOIN orders o ON o.id = s.order_id WHERE s.order_id = ?", Boolean.class, orderId))
                .isTrue();
        String lease = new Participants(orderId).command("ReserveInventory").path("leaseExpiresAt").asString();
        assertThat(jdbc.queryForObject("SELECT ?::timestamptz = lease_expires_at FROM saga_instance WHERE order_id = ?",
                Boolean.class, lease, orderId)).isTrue();
    }

    @Test
    void insufficientStockRejectsTheOrderWithoutEverRequestingPayment() {
        UUID orderId = place();
        new Participants(orderId).fenced().reservationFailed();

        assertThat(orderStatus(orderId)).isEqualTo("REJECTED");
        assertThat(sagas(orderId)).containsExactly("PLACEMENT:COMPLETED:1");
        assertThat(commands(orderId)).noneMatch(c -> c.startsWith("AuthorizePayment"));
        assertThat(events(orderId)).containsExactly("OrderRejected");
    }

    @Test
    void duplicateAndLateRepliesChangeNothing() {
        UUID orderId = place();
        Participants p = new Participants(orderId).fenced().reserved();

        // F17: the same outcome re-emitted (a re-issued command) finds the step no longer in flight.
        p.reserved();
        p.fenced();
        assertThat(orderStatus(orderId)).isEqualTo("INVENTORY_RESERVED");
        assertThat(commands(orderId)).filteredOn(c -> c.startsWith("AuthorizePayment")).hasSize(1);
        assertThat(observations(orderId, "DUPLICATE")).isEqualTo(3);

        // A re-emitted authorization arms the commit once, never twice.
        p.authorized();
        p.authorized();
        assertThat(orderStatus(orderId)).isEqualTo("PAYMENT_AUTHORIZED");
        assertThat(commands(orderId)).filteredOn(c -> c.startsWith("CommitInventory")).hasSize(1);
    }

    @Test
    void aReplyForAnotherSagaOrGenerationIsRecordedButNeverApplied() {
        UUID orderId = place();
        Participants p = new Participants(orderId).fenced();
        var reserve = p.command("ReserveInventory");

        p.apply(engine::inventoryReserved, "InventoryReserved", new com.dcp.events.inventory.InventoryMessages
                .InventoryReserved(orderId, UUID.randomUUID(), "RESERVE_INVENTORY", 1, "x", UUID.randomUUID(), null,
                java.util.List.of()));
        p.apply(engine::inventoryReserved, "InventoryReserved", new com.dcp.events.inventory.InventoryMessages
                .InventoryReserved(orderId, UUID.fromString(reserve.path("sagaId").asString()), "RESERVE_INVENTORY", 2,
                "x", UUID.randomUUID(), null, java.util.List.of()));
        p.apply(engine::inventoryReserved, "InventoryReserved", new com.dcp.events.inventory.InventoryMessages
                .InventoryReserved(UUID.randomUUID(), UUID.randomUUID(), "RESERVE_INVENTORY", 1, "x",
                UUID.randomUUID(), null, java.util.List.of()));

        assertThat(orderStatus(orderId)).isEqualTo("PENDING");
        assertThat(observations(orderId, "STALE_SAGA")).isEqualTo(2);
        assertThat(stepStatus(orderId, "RESERVE_INVENTORY")).isEqualTo("IN_FLIGHT");
    }

    @Test
    void aFenceAcknowledgedAtTheWrongGenerationOpensAnIntentConflict() {
        UUID orderId = place();
        Participants p = new Participants(orderId);

        p.inventoryFencedAt(2);

        assertThat(sagas(orderId)).containsExactly("PLACEMENT:SUSPENDED:1");
        assertThat(cases(orderId)).containsExactly("INTENT_CONFLICT:AWAITING_OPERATOR");
        assertThat(orderStatus(orderId)).as("a case never changes the order").isEqualTo("PENDING");
        assertThat(events(orderId)).containsExactly("OrderReconciliationRequired");
        p.paymentFenced(null);
        assertThat(commands(orderId)).noneMatch(c -> c.startsWith("ReserveInventory"));
    }

    @Test
    void aRejectedFenceOpensAnIntentConflictAndNoBusinessCommandIsIssued() {
        UUID orderId = place();
        Participants p = new Participants(orderId);
        p.inventoryFenced(null);

        p.paymentFenceRejected();

        assertThat(cases(orderId)).containsExactly("INTENT_CONFLICT:AWAITING_OPERATOR");
        assertThat(commands(orderId)).noneMatch(c -> c.startsWith("ReserveInventory"));
    }

    @Test
    void aStaleRejectionOfTheActiveStepMeansTheParticipantDisagreesAboutTheGeneration() {
        UUID orderId = place();
        Participants p = new Participants(orderId).fenced();
        var reserve = p.command("ReserveInventory");

        p.apply(e -> engine.staleRejected(e, orderId, UUID.fromString(reserve.path("sagaId").asString()), 1,
                "RESERVE_INVENTORY"), "StaleSagaCommandRejected", new com.dcp.events.inventory.InventoryMessages
                .StaleSagaCommandRejected("inventory-service", orderId, UUID.fromString(reserve.path("sagaId").asString()),
                "RESERVE_INVENTORY", 1, reserve.path("operationKey").asString(), "ReserveInventory", 2));

        assertThat(cases(orderId)).containsExactly("INTENT_CONFLICT:AWAITING_OPERATOR");
        assertThat(orderStatus(orderId)).isEqualTo("PENDING");
    }

    @Test
    void lostRepliesAreRecoveredByReissuingTheSameCommand() {
        UUID orderId = place();
        Participants p = new Participants(orderId).fenced();
        String key = p.command("ReserveInventory").path("operationKey").asString();

        stepDue(orderId, "RESERVE_INVENTORY");
        scheduler.runOnce();

        assertThat(commands(orderId)).filteredOn(c -> c.startsWith("ReserveInventory")).hasSize(2);
        assertThat(p.command("ReserveInventory").path("operationKey").asString()).as("same business operation")
                .isEqualTo(key);
        assertThat(jdbc.queryForObject("SELECT attempts FROM saga_step st JOIN saga_instance s ON s.id = st.saga_id "
                + "WHERE s.order_id = ? AND st.step = 'RESERVE_INVENTORY'", Integer.class, orderId)).isEqualTo(2);
        p.reserved();
        assertThat(orderStatus(orderId)).isEqualTo("INVENTORY_RESERVED");
    }
}
