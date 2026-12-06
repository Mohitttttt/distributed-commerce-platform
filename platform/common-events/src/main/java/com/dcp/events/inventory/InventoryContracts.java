package com.dcp.events.inventory;

import com.dcp.events.Exchanges;
import com.dcp.events.MessageContract;
import com.dcp.events.inventory.InventoryMessages.CommitInventory;
import com.dcp.events.inventory.InventoryMessages.FenceOrder;
import com.dcp.events.inventory.InventoryMessages.InventoryCommitFailed;
import com.dcp.events.inventory.InventoryMessages.InventoryCommitted;
import com.dcp.events.inventory.InventoryMessages.InventoryReleased;
import com.dcp.events.inventory.InventoryMessages.InventoryReservationExpired;
import com.dcp.events.inventory.InventoryMessages.InventoryReservationFailed;
import com.dcp.events.inventory.InventoryMessages.InventoryReserved;
import com.dcp.events.inventory.InventoryMessages.InventoryRestocked;
import com.dcp.events.inventory.InventoryMessages.OrderFenceRejected;
import com.dcp.events.inventory.InventoryMessages.OrderFenced;
import com.dcp.events.inventory.InventoryMessages.ReleaseInventory;
import com.dcp.events.inventory.InventoryMessages.ReserveInventory;
import com.dcp.events.inventory.InventoryMessages.RestockInventory;
import com.dcp.events.inventory.InventoryMessages.StaleSagaCommandRejected;

/**
 * Wire identities of the inventory messages. Command keys match order-service's topic permission;
 * reply keys match inventory-service's (infra/docker/rabbitmq/access-control.json).
 */
public final class InventoryContracts {

    /** Aggregate used for reply ordering: all replies about one order are published in order. */
    public static final String REPLY_AGGREGATE = "InventoryOrder";

    public static final MessageContract<FenceOrder> FENCE_ORDER = command("FenceOrder", "inventory.fence", FenceOrder.class);
    public static final MessageContract<ReserveInventory> RESERVE = command("ReserveInventory", "inventory.reserve",
            ReserveInventory.class);
    public static final MessageContract<CommitInventory> COMMIT = command("CommitInventory", "inventory.commit",
            CommitInventory.class);
    public static final MessageContract<ReleaseInventory> RELEASE = command("ReleaseInventory", "inventory.release",
            ReleaseInventory.class);
    public static final MessageContract<RestockInventory> RESTOCK = command("RestockInventory", "inventory.restock",
            RestockInventory.class);

    public static final MessageContract<OrderFenced> ORDER_FENCED = reply("OrderFenced", "order.inventory-fenced",
            OrderFenced.class);
    public static final MessageContract<OrderFenceRejected> ORDER_FENCE_REJECTED = reply("OrderFenceRejected",
            "order.inventory-fence-rejected", OrderFenceRejected.class);
    public static final MessageContract<InventoryReserved> RESERVED = reply("InventoryReserved",
            "order.inventory-reserved", InventoryReserved.class);
    public static final MessageContract<InventoryReservationFailed> RESERVATION_FAILED = reply(
            "InventoryReservationFailed", "order.inventory-reservation-failed", InventoryReservationFailed.class);
    public static final MessageContract<InventoryReservationExpired> RESERVATION_EXPIRED = reply(
            "InventoryReservationExpired", "order.inventory-reservation-expired", InventoryReservationExpired.class);
    public static final MessageContract<InventoryCommitted> COMMITTED = reply("InventoryCommitted",
            "order.inventory-committed", InventoryCommitted.class);
    public static final MessageContract<InventoryCommitFailed> COMMIT_FAILED = reply("InventoryCommitFailed",
            "order.inventory-commit-failed", InventoryCommitFailed.class);
    public static final MessageContract<InventoryReleased> RELEASED = reply("InventoryReleased",
            "order.inventory-released", InventoryReleased.class);
    public static final MessageContract<InventoryRestocked> RESTOCKED = reply("InventoryRestocked",
            "order.inventory-restocked", InventoryRestocked.class);
    public static final MessageContract<StaleSagaCommandRejected> STALE_COMMAND_REJECTED = reply(
            "StaleSagaCommandRejected", "order.inventory-stale-command-rejected", StaleSagaCommandRejected.class);

    private InventoryContracts() {
    }

    private static <T> MessageContract<T> command(String type, String key, Class<T> payload) {
        return new MessageContract<>(type, 1, Exchanges.COMMANDS, key, payload);
    }

    private static <T> MessageContract<T> reply(String type, String key, Class<T> payload) {
        return new MessageContract<>(type, 1, Exchanges.REPLIES, key, payload);
    }
}
