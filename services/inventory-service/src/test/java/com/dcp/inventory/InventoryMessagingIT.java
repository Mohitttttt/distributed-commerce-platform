package com.dcp.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.dcp.events.MessageEnvelope;
import com.dcp.events.catalog.ProductEventPayload;
import com.dcp.events.inventory.InventoryMessages.FenceOrder;
import com.dcp.events.inventory.InventoryMessages.Line;
import com.dcp.events.inventory.InventoryMessages.ReserveInventory;
import com.dcp.messaging.broker.RabbitMqBroker;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Inventory on the provisioned broker (§7.1, §8.2, §9.2): order-service publishes commands to
 * {@code commerce.commands}; inventory consumes them, replies through its outbox to
 * {@code order.replies.q}; catalog's {@code ProductCreated} creates stock items; a duplicate
 * delivery has one effect; no other service can fence an order.
 */
class InventoryMessagingIT extends AbstractInventoryIT {

    private static final JsonMapper JSON = JsonMapper.builder().findAndAddModules().build();
    /** Replies received from order.replies.q, by orderId (other tests' replies land there too). */
    private static final Map<String, List<JsonNode>> REPLIES = new ConcurrentHashMap<>();
    private static Connection replyConnection;

    /** Order's side of the reply queue: a push consumer, as order-service, for the whole class. */
    @BeforeAll
    static void consumeReplies() throws Exception {
        replyConnection = RabbitMqBroker.shared().connect("order-service");
        Channel channel = replyConnection.createChannel();
        channel.basicQos(250);
        channel.basicConsume("order.replies.q", true, (tag, delivery) -> {
            JsonNode envelope = JSON.readTree(delivery.getBody());
            REPLIES.computeIfAbsent(envelope.get("aggregateId").asString(), id -> new CopyOnWriteArrayList<>())
                    .add(envelope);
        }, tag -> { });
    }

    @AfterAll
    static void stopConsuming() throws Exception {
        replyConnection.close();
    }

    /** Earlier test classes in this JVM leave replies in the outbox; start from a published outbox. */
    @BeforeEach
    void outboxPublished() {
        await().atMost(Duration.ofSeconds(60)).until(() -> jdbc.queryForObject(
                "SELECT count(*) FROM outbox_message WHERE published_at IS NULL", Integer.class) == 0);
    }

    @Test
    void aSagaDrivesInventoryThroughTheBroker() throws Exception {
        String sku = stock(3);
        UUID orderId = UUID.randomUUID();
        UUID sagaId = UUID.randomUUID();

        publish("order-service", "commerce.commands", "inventory.fence", envelope("FenceOrder",
                new FenceOrder(orderId, 0, 1, UUID.randomUUID(), sagaId, null, "FENCE_INVENTORY")));
        JsonNode fenced = awaitReply(orderId, "OrderFenced");
        assertThat(fenced.get("payload").get("acceptedGeneration").asLong()).isEqualTo(1);
        assertThat(fenced.get("producer").asString()).isEqualTo("inventory-service");

        MessageEnvelope<ReserveInventory> reserve = envelope("ReserveInventory", new ReserveInventory(orderId, sagaId,
                "RESERVE_INVENTORY", 1, "op-reserve", List.of(new Line(sku, 2)), leaseInSeconds(600)));
        publish("order-service", "commerce.commands", "inventory.reserve", reserve);
        JsonNode reserved = awaitReply(orderId, "InventoryReserved");
        assertThat(reserved.get("causationId").asString()).isEqualTo(reserve.messageId().toString());
        assertThat(reserved.get("payload").get("operationKey").asString()).isEqualTo("op-reserve");

        // The same delivery again (broker redelivery after a lost ack): deduplicated, no second reply.
        publish("order-service", "commerce.commands", "inventory.reserve", reserve);
        await().atMost(Duration.ofSeconds(10)).until(() -> jdbc.queryForObject(
                "SELECT count(*) FROM processed_message WHERE message_id = ?", Integer.class, reserve.messageId()) == 1
                && queueDepth("inventory.commands.q") == 0);
        assertThat(reserved(sku)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_message WHERE aggregate_id = ? "
                + "AND message_type = 'InventoryReserved'", Integer.class, orderId.toString())).isEqualTo(1);
    }

    @Test
    void productCreatedCreatesAStockItemOnce() throws Exception {
        String sku = uniqueSku();
        UUID productId = UUID.randomUUID();
        MessageEnvelope<ProductEventPayload> created = new MessageEnvelope<>(UUID.randomUUID(), "ProductCreated", 1,
                Instant.now(), "catalog-service", UUID.randomUUID(), null, "Product", productId.toString(), null,
                new ProductEventPayload(productId, sku, "Lamp", new BigDecimal("19.9900"), "EUR", "ACTIVE", null, 0,
                        Instant.now()));

        publish("catalog-service", "commerce.events", "catalog.product-created", created);
        await().atMost(Duration.ofSeconds(10)).until(() -> jdbc.queryForObject(
                "SELECT count(*) FROM stock_item WHERE sku = ?", Integer.class, sku) == 1);
        assertThat(onHand(sku)).isZero();
        assertThat(reserved(sku)).isZero();

        jdbc.update("UPDATE stock_item SET on_hand = 9 WHERE sku = ?", sku);
        MessageEnvelope<ProductEventPayload> replayed = new MessageEnvelope<>(UUID.randomUUID(), "ProductCreated", 1,
                Instant.now(), "catalog-service", UUID.randomUUID(), null, "Product", productId.toString(), null,
                created.payload());
        publish("catalog-service", "commerce.events", "catalog.product-created", replayed);
        await().atMost(Duration.ofSeconds(10)).until(() -> jdbc.queryForObject(
                "SELECT count(*) FROM processed_message WHERE message_id = ?", Integer.class,
                replayed.messageId()) == 1);
        assertThat(onHand(sku)).as("a replayed event never resets stock").isEqualTo(9);
    }

    @Test
    void noOtherServiceCanFenceAnOrder() throws Exception {
        UUID orderId = UUID.randomUUID();
        for (String user : List.of("catalog-service", "inventory-service", "payment-service")) {
            assertThatThrownBy(() -> publish(user, "commerce.commands", "inventory.fence", envelope("FenceOrder",
                    new FenceOrder(orderId, 0, 1, UUID.randomUUID(), UUID.randomUUID(), null, "FENCE_INVENTORY"))))
                    .as(user).hasStackTraceContaining("ACCESS_REFUSED");
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM order_fence WHERE order_id = ?", Integer.class, orderId))
                .isZero();
    }

    private static void publish(String user, String exchange, String routingKey, MessageEnvelope<?> envelope)
            throws Exception {
        RabbitMqBroker broker = RabbitMqBroker.shared();
        try (Connection connection = broker.connect(user); Channel channel = connection.createChannel()) {
            channel.confirmSelect();
            AMQP.BasicProperties properties = new AMQP.BasicProperties.Builder()
                    .messageId(envelope.messageId().toString()).type(envelope.messageType())
                    .contentType("application/json").deliveryMode(2).build();
            channel.basicPublish(exchange, routingKey, true, properties, JSON.writeValueAsBytes(envelope));
            channel.waitForConfirmsOrDie(5_000);
        }
    }

    private static JsonNode awaitReply(UUID orderId, String type) {
        return await().atMost(Duration.ofSeconds(15)).until(() -> REPLIES.getOrDefault(orderId.toString(), List.of())
                .stream().filter(reply -> type.equals(reply.get("messageType").asString())).findFirst().orElse(null),
                reply -> reply != null);
    }

    private static long queueDepth(String queue) throws Exception {
        try (Connection connection = RabbitMqBroker.shared().connectAsAdministrator();
             Channel channel = connection.createChannel()) {
            return channel.queueDeclarePassive(queue).getMessageCount();
        }
    }
}
