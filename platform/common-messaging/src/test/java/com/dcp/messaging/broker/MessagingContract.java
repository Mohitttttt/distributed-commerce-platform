package com.dcp.messaging.broker;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Independent test oracle for the approved messaging security design (PROJECT_SPEC.md §7.1, §6.3).
 * It is deliberately written out by hand rather than derived from the JSON files under test.
 *
 * <p>Command keys are exact spec values. Reply and event keys map the message types named in the
 * spec (§4.3, §4.4, §4.6, §6.3, §6.5) onto the {@code <service>.<message>} convention; they become
 * normative when the {@code common-events} contract is written.
 */
final class MessagingContract {

    static final String VHOST = "dcp";

    static final String COMMANDS = "commerce.commands";
    static final String REPLIES = "commerce.replies";
    static final String EVENTS = "commerce.events";
    static final String DLX = "commerce.dlx";
    static final List<String> EXCHANGES = List.of(COMMANDS, REPLIES, EVENTS, DLX);

    static final String ORDER = "order-service";
    static final String INVENTORY = "inventory-service";
    static final String PAYMENT = "payment-service";
    static final String CATALOG = "catalog-service";
    static final String IDENTITY = "identity-service";
    static final String NOTIFICATION = "notification-service";
    static final List<String> APPLICATION_USERS = List.of(ORDER, INVENTORY, PAYMENT, CATALOG, IDENTITY, NOTIFICATION);
    static final List<String> NON_ORDER_USERS = List.of(INVENTORY, PAYMENT, CATALOG, IDENTITY, NOTIFICATION);

    static final String INVENTORY_FENCE = "inventory.fence";
    static final String PAYMENT_FENCE = "payment.fence";
    static final List<String> FENCE_KEYS = List.of(INVENTORY_FENCE, PAYMENT_FENCE);

    static final List<String> INVENTORY_COMMANDS = List.of(
            "inventory.reserve", "inventory.commit", "inventory.release", "inventory.restock", INVENTORY_FENCE);
    static final List<String> PAYMENT_COMMANDS = List.of(
            "payment.authorize", "payment.capture", "payment.void", "payment.refund", PAYMENT_FENCE);

    static final List<String> INVENTORY_REPLIES = List.of(
            "order.inventory-fenced", "order.inventory-fence-rejected", "order.inventory-reserved",
            "order.inventory-reservation-failed", "order.inventory-reservation-expired",
            "order.inventory-committed", "order.inventory-commit-failed", "order.inventory-released",
            "order.inventory-restocked", "order.inventory-stale-command-rejected");
    static final List<String> PAYMENT_REPLIES = List.of(
            "order.payment-fenced", "order.payment-fence-rejected", "order.payment-authorized",
            "order.payment-declined", "order.payment-captured", "order.payment-capture-failed",
            "order.payment-voided", "order.payment-void-rejected", "order.payment-refunded",
            "order.payment-refund-failed", "order.payment-stale-command-rejected");

    static final List<String> ORDER_EVENTS = List.of(
            "order.confirmed", "order.rejected", "order.cancelled", "order.refunded",
            "order.reconciliation-required");
    static final List<String> CATALOG_EVENTS = List.of(
            "catalog.product-created", "catalog.product-updated", "catalog.product-archived");
    static final List<String> IDENTITY_EVENTS = List.of("identity.user-registered");

    static final String INVENTORY_COMMANDS_Q = "inventory.commands.q";
    static final String PAYMENT_COMMANDS_Q = "payment.commands.q";
    static final String ORDER_REPLIES_Q = "order.replies.q";
    static final String INVENTORY_EVENTS_Q = "inventory.events.q";
    static final String NOTIFICATION_EVENTS_Q = "notification.events.q";
    static final List<String> MAIN_QUEUES = List.of(
            INVENTORY_COMMANDS_Q, PAYMENT_COMMANDS_Q, ORDER_REPLIES_Q, INVENTORY_EVENTS_Q, NOTIFICATION_EVENTS_Q);
    static final List<String> COMMAND_QUEUES = List.of(INVENTORY_COMMANDS_Q, PAYMENT_COMMANDS_Q);

    static List<String> deadLetterQueues() {
        return MAIN_QUEUES.stream().map(MessagingContract::deadLetterQueue).toList();
    }

    static List<String> allQueues() {
        return java.util.stream.Stream.concat(MAIN_QUEUES.stream(), deadLetterQueues().stream()).toList();
    }

    static String deadLetterQueue(String queue) {
        return queue + ".dlq";
    }

    /** Queues each application identity may consume from (read permission). DLQs: administrator only. */
    static final Map<String, Set<String>> CONSUMABLE_QUEUES = Map.of(
            ORDER, Set.of(ORDER_REPLIES_Q),
            INVENTORY, Set.of(INVENTORY_COMMANDS_Q, INVENTORY_EVENTS_Q),
            PAYMENT, Set.of(PAYMENT_COMMANDS_Q),
            CATALOG, Set.of(),
            IDENTITY, Set.of(),
            NOTIFICATION, Set.of(NOTIFICATION_EVENTS_Q));

    /** Exactly the (exchange, routing key) pairs each identity may publish. */
    static final Map<String, Map<String, List<String>>> PUBLISHABLE = Map.of(
            ORDER, Map.of(COMMANDS, concat(INVENTORY_COMMANDS, PAYMENT_COMMANDS), EVENTS, ORDER_EVENTS),
            INVENTORY, Map.of(REPLIES, INVENTORY_REPLIES),
            PAYMENT, Map.of(REPLIES, PAYMENT_REPLIES),
            CATALOG, Map.of(EVENTS, CATALOG_EVENTS),
            IDENTITY, Map.of(EVENTS, IDENTITY_EVENTS),
            NOTIFICATION, Map.of());

    // ------------------------------------------------ queue type and retry policy (§7.4, §7.5)

    static final String QUEUE_TYPE = "quorum";
    static final int DELIVERY_LIMIT = 4;
    static final int DELAYED_RETRY_MIN_MILLIS = 2_000;
    static final int DELAYED_RETRY_MAX_MILLIS = 8_000;
    static final int MAIN_QUEUE_MAX_LENGTH = 20_000;
    static final int DEAD_LETTER_QUEUE_MAX_LENGTH = 10_000;
    // int, not long: JSON numbers in the definitions and the management API deserialize as Integer.
    static final int MAIN_QUEUE_MAX_LENGTH_BYTES = 32 * 1024 * 1024;
    static final int DEAD_LETTER_QUEUE_MAX_LENGTH_BYTES = 16 * 1024 * 1024;
    static final int MAX_MESSAGE_SIZE_BYTES = 128 * 1024;

    /** The complete effective policy each main queue must have. */
    static Map<String, Object> mainQueuePolicy(String queue) {
        return Map.of(
                "dead-letter-exchange", DLX,
                "dead-letter-routing-key", deadLetterQueue(queue),
                "dead-letter-strategy", "at-least-once",
                "overflow", "reject-publish",
                "max-length", MAIN_QUEUE_MAX_LENGTH,
                "max-length-bytes", MAIN_QUEUE_MAX_LENGTH_BYTES,
                "delivery-limit", DELIVERY_LIMIT,
                "delayed-retry-type", "all",
                "delayed-retry-min", DELAYED_RETRY_MIN_MILLIS,
                "delayed-retry-max", DELAYED_RETRY_MAX_MILLIS);
    }

    /**
     * DLQs: bounded with back-pressure, and no delivery limit, because they have no DLX and a limit
     * would silently delete parked messages.
     */
    static final Map<String, Object> DEAD_LETTER_QUEUE_POLICY = Map.of(
            "overflow", "reject-publish",
            "max-length", DEAD_LETTER_QUEUE_MAX_LENGTH,
            "max-length-bytes", DEAD_LETTER_QUEUE_MAX_LENGTH_BYTES,
            "delivery-limit", -1);

    /** Broker-side retry delay before redelivery number {@code deliveryCount + 1} (linear, capped). */
    static long expectedRetryDelayMillis(int deliveryCount) {
        return Math.min((long) DELAYED_RETRY_MIN_MILLIS * deliveryCount, DELAYED_RETRY_MAX_MILLIS);
    }

    private MessagingContract() {
    }

    private static List<String> concat(List<String> first, List<String> second) {
        return java.util.stream.Stream.concat(first.stream(), second.stream()).toList();
    }
}
