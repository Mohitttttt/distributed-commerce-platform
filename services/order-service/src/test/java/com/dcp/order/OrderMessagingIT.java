package com.dcp.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.dcp.events.MessageEnvelope;
import com.dcp.events.inventory.InventoryMessages;
import com.dcp.events.payment.PaymentMessages;
import com.dcp.messaging.broker.RabbitMqBroker;
import com.dcp.web.id.UuidV7;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Order on the provisioned broker (§7.1, §8.2, §9.2). Participant doubles connect as
 * inventory-service and payment-service: they read the commands Order's relay published to their
 * queues and answer on {@code commerce.replies} under their own routing keys, so the same reply type
 * from two participants reaches the right handler (ADR-0007 §5). Order's events reach
 * {@code notification.events.q}.
 */
class OrderMessagingIT extends AbstractOrderIT {

    private static final JsonMapper JSON = JsonMapper.builder().findAndAddModules().build();
    /** Commands received by the doubles, by orderId (other tests' commands land there too). */
    private static final Map<String, List<JsonNode>> COMMANDS = new ConcurrentHashMap<>();
    private static final Map<String, List<JsonNode>> EVENTS = new ConcurrentHashMap<>();
    private static Connection inventory;
    private static Connection payment;
    private static Connection notification;

    @BeforeAll
    static void participants() throws Exception {
        RabbitMqBroker broker = RabbitMqBroker.shared();
        inventory = broker.connect("inventory-service");
        payment = broker.connect("payment-service");
        notification = broker.connect("notification-service");
        consume(inventory, "inventory.commands.q", COMMANDS);
        consume(payment, "payment.commands.q", COMMANDS);
        consume(notification, "notification.events.q", EVENTS);
    }

    private static void consume(Connection connection, String queue, Map<String, List<JsonNode>> into)
            throws Exception {
        Channel channel = connection.createChannel();
        channel.basicQos(250);
        channel.basicConsume(queue, true, (tag, delivery) -> {
            JsonNode envelope = JSON.readTree(delivery.getBody());
            into.computeIfAbsent(envelope.get("aggregateId").asString(), id -> new CopyOnWriteArrayList<>())
                    .add(envelope);
        }, tag -> { });
    }

    @AfterAll
    static void close() throws Exception {
        for (Connection connection : List.of(inventory, payment, notification)) {
            connection.close();
        }
    }

    @Test
    void aSagaRunsToConfirmationThroughTheBroker() throws Exception {
        UUID orderId = place();

        JsonNode inventoryFence = awaitCommand(orderId, "FenceOrder", "FENCE_INVENTORY");
        JsonNode paymentFence = awaitCommand(orderId, "FenceOrder", "FENCE_PAYMENT");
        assertThat(inventoryFence.path("producer").asString()).isEqualTo("order-service");
        replyFenced("inventory-service", "order.inventory-fenced", inventoryFence, true);
        replyFenced("payment-service", "order.payment-fenced", paymentFence, false);

        JsonNode reserve = awaitCommand(orderId, "ReserveInventory", null);
        assertThat(reserve.path("causationId").isNull()).as("caused by a reply").isFalse();
        JsonNode r = reserve.path("payload");
        publish("inventory-service", "order.inventory-reserved", "InventoryReserved", orderId,
                new InventoryMessages.InventoryReserved(orderId, sagaId(r), "RESERVE_INVENTORY", 1,
                        r.path("operationKey").asString(), UUID.randomUUID(), Instant.now(), List.of()));

        JsonNode a = awaitCommand(orderId, "AuthorizePayment", null).path("payload");
        assertThat(a.path("amount").decimalValue()).isEqualByComparingTo("20.00");
        publish("payment-service", "order.payment-authorized", "PaymentAuthorized", orderId,
                new PaymentMessages.PaymentAuthorized(orderId, sagaId(a), "AUTHORIZE_PAYMENT", 1,
                        a.path("operationKey").asString(), UUID.randomUUID(), Instant.now().plusSeconds(3600)));

        JsonNode c = awaitCommand(orderId, "CommitInventory", null).path("payload");
        publish("inventory-service", "order.inventory-committed", "InventoryCommitted", orderId,
                new InventoryMessages.InventoryCommitted(orderId, sagaId(c), "COMMIT_INVENTORY", 1,
                        c.path("operationKey").asString(), UUID.randomUUID()));

        JsonNode p = awaitCommand(orderId, "CapturePayment", null).path("payload");
        publish("payment-service", "order.payment-captured", "PaymentCaptured", orderId,
                new PaymentMessages.PaymentCaptured(orderId, sagaId(p), "CAPTURE_PAYMENT", 1,
                        p.path("operationKey").asString(), UUID.randomUUID()));

        await().atMost(Duration.ofSeconds(20)).until(() -> "CONFIRMED".equals(orderStatus(orderId)));
        JsonNode confirmed = await().atMost(Duration.ofSeconds(20)).until(() -> EVENTS.getOrDefault(
                orderId.toString(), List.of()).stream().findFirst().orElse(null), e -> e != null);
        assertThat(confirmed.path("messageType").asString()).isEqualTo("OrderConfirmed");
        assertThat(confirmed.path("payload").path("totalAmount").decimalValue()).isEqualByComparingTo("20.00");
    }

    @Test
    void aDuplicateReplyDeliveryHasOneEffect() throws Exception {
        UUID orderId = place();
        JsonNode fence = awaitCommand(orderId, "FenceOrder", "FENCE_INVENTORY");
        MessageEnvelope<?> reply = fencedEnvelope("inventory-service", fence, true);

        publish("inventory-service", "order.inventory-fenced", reply);
        publish("inventory-service", "order.inventory-fenced", reply);

        await().atMost(Duration.ofSeconds(20)).until(() -> jdbc.queryForObject(
                "SELECT count(*) FROM processed_message WHERE message_id = ?", Integer.class, reply.messageId()) == 1);
        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(5)).until(() -> "SUCCEEDED".equals(
                stepStatus(orderId, "FENCE_INVENTORY")));
        assertThat(observations(orderId, "DUPLICATE")).as("the second delivery never reached the saga").isZero();
    }

    @Test
    void aParticipantCannotSpeakForTheOther() {
        // Payment's broker identity may not publish Inventory's replies, nor Order's commands.
        UUID orderId = UUID.randomUUID();
        assertThatThrownBy(() -> publish("payment-service", "order.inventory-fenced", "OrderFenced", orderId,
                new InventoryMessages.OrderFenced("payment-service", orderId, UUID.randomUUID(), UUID.randomUUID(),
                        null, "FENCE_INVENTORY", 1, null))).hasStackTraceContaining("ACCESS_REFUSED");
        assertThatThrownBy(() -> publish("inventory-service", "commerce.commands", "payment.capture", "CapturePayment",
                orderId, Map.of())).hasStackTraceContaining("ACCESS_REFUSED");
    }

    // ---- helpers ----------------------------------------------------------------------------

    private static UUID sagaId(JsonNode payload) {
        return UUID.fromString(payload.path("sagaId").asString());
    }

    private static JsonNode awaitCommand(UUID orderId, String type, String step) {
        return await().atMost(Duration.ofSeconds(20)).until(() -> COMMANDS.getOrDefault(orderId.toString(), List.of())
                .stream().filter(c -> type.equals(c.path("messageType").asString()))
                .filter(c -> step == null || step.equals(c.path("payload").path("step").asString()))
                .reduce((first, second) -> second).orElse(null), c -> c != null);
    }

    private void replyFenced(String producer, String routingKey, JsonNode command, boolean inventorySide)
            throws Exception {
        publish(producer, routingKey, fencedEnvelope(producer, command, inventorySide));
    }

    private static MessageEnvelope<?> fencedEnvelope(String producer, JsonNode command, boolean inventorySide) {
        JsonNode c = command.path("payload");
        UUID orderId = UUID.fromString(c.path("orderId").asString());
        UUID control = UUID.fromString(c.path("controlOperationId").asString());
        long generation = c.path("newGeneration").asLong();
        Object payload = inventorySide
                ? new InventoryMessages.OrderFenced(producer, orderId, control, sagaId(c), null, c.path("step").asString(),
                        generation, new InventoryMessages.InventorySnapshot(orderId, generation, null, null, List.of()))
                : new PaymentMessages.OrderFenced(producer, orderId, control, sagaId(c), null, c.path("step").asString(),
                        generation, new PaymentMessages.PaymentSnapshot(orderId, generation, null, null, List.of()));
        return envelope(producer, "OrderFenced", orderId, command, payload);
    }

    private static MessageEnvelope<Object> envelope(String producer, String type, UUID orderId, JsonNode cause,
                                                    Object payload) {
        return new MessageEnvelope<>(UuidV7.generate(Clock.systemUTC()), type, 1, Instant.now(), producer, orderId,
                cause == null ? null : UUID.fromString(cause.path("messageId").asString()),
                producer.equals("payment-service") ? "PaymentOrder" : "InventoryOrder", orderId.toString(), null,
                payload);
    }

    private static void publish(String producer, String routingKey, String type, UUID orderId, Object payload)
            throws Exception {
        publish(producer, "commerce.replies", routingKey, envelope(producer, type, orderId, null, payload));
    }

    private static void publish(String producer, String exchange, String routingKey, String type, UUID orderId,
                                Object payload) throws Exception {
        publish(producer, exchange, routingKey, envelope(producer, type, orderId, null, payload));
    }

    private static void publish(String producer, String routingKey, MessageEnvelope<?> envelope) throws Exception {
        publish(producer, "commerce.replies", routingKey, envelope);
    }

    private static void publish(String user, String exchange, String routingKey, MessageEnvelope<?> envelope)
            throws Exception {
        try (Connection connection = RabbitMqBroker.shared().connect(user); Channel channel = connection.createChannel()) {
            channel.confirmSelect();
            AMQP.BasicProperties properties = new AMQP.BasicProperties.Builder()
                    .messageId(envelope.messageId().toString()).type(envelope.messageType())
                    .correlationId(String.valueOf(envelope.correlationId()))
                    .contentType("application/json").deliveryMode(2)
                    .headers(Map.of("schemaVersion", envelope.schemaVersion())).build();
            channel.basicPublish(exchange, routingKey, true, properties, JSON.writeValueAsBytes(envelope));
            channel.waitForConfirmsOrDie(5_000);
        }
    }
}
