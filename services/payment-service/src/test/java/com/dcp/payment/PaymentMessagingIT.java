package com.dcp.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.dcp.events.MessageEnvelope;
import com.dcp.events.payment.PaymentMessages.AuthorizePayment;
import com.dcp.events.payment.PaymentMessages.FenceOrder;
import com.dcp.messaging.broker.RabbitMqBroker;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import java.time.Duration;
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
 * Payment on the provisioned broker (§7.1, §8.2, §9.2): order-service publishes commands to
 * {@code commerce.commands}; payment consumes them from {@code payment.commands.q} and replies
 * through its outbox to {@code order.replies.q} under {@code order.payment-*}; a duplicate delivery
 * has one effect; no other service can fence or charge an order.
 */
class PaymentMessagingIT extends AbstractPaymentIT {

    private static final JsonMapper JSON = JsonMapper.builder().findAndAddModules().build();
    /** Replies received from order.replies.q, by orderId (other tests' replies land there too). */
    private static final Map<String, List<JsonNode>> REPLIES = new ConcurrentHashMap<>();
    private static Connection replyConnection;

    @BeforeAll
    static void consumeReplies() throws Exception {
        replyConnection = RabbitMqBroker.shared().connect("order-service");
        Channel channel = replyConnection.createChannel();
        channel.basicQos(250);
        channel.basicConsume("order.replies.q", true, (tag, delivery) -> {
            JsonNode envelope = JSON.readTree(delivery.getBody());
            REPLIES.computeIfAbsent(envelope.get("aggregateId").asString(),
                    id -> new CopyOnWriteArrayList<>()).add(withRoutingKey(envelope, delivery.getEnvelope().getRoutingKey()));
        }, tag -> { });
    }

    private static JsonNode withRoutingKey(JsonNode envelope, String routingKey) {
        ((tools.jackson.databind.node.ObjectNode) envelope).put("_routingKey", routingKey);
        return envelope;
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
    void aSagaDrivesPaymentThroughTheBroker() throws Exception {
        UUID orderId = UUID.randomUUID();
        UUID sagaId = UUID.randomUUID();

        publish("order-service", "commerce.commands", "payment.fence", envelope("FenceOrder",
                new FenceOrder(orderId, 0, 1, sagaId, sagaId, null, "FENCE_PAYMENT")));
        JsonNode fenced = awaitReply(orderId, "OrderFenced");
        assertThat(fenced.get("_routingKey").asString()).isEqualTo("order.payment-fenced");
        assertThat(fenced.get("producer").asString()).isEqualTo("payment-service");
        assertThat(fenced.get("aggregateType").asString()).isEqualTo("PaymentOrder");

        MessageEnvelope<AuthorizePayment> authorize = envelope("AuthorizePayment", new AuthorizePayment(orderId, sagaId,
                "AUTHORIZE_PAYMENT", 1, sagaId + ":AUTHORIZE_PAYMENT", UUID.randomUUID(), AMOUNT, "USD"));
        publish("order-service", "commerce.commands", "payment.authorize", authorize);
        publish("order-service", "commerce.commands", "payment.authorize", authorize);
        JsonNode authorized = awaitReply(orderId, "PaymentAuthorized");
        assertThat(authorized.get("causationId").asString()).isEqualTo(authorize.messageId().toString());

        await().atMost(Duration.ofSeconds(15)).until(() -> jdbc.queryForObject(
                "SELECT count(*) FROM processed_message WHERE message_id = ?", Integer.class,
                authorize.messageId()) == 1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_operation o JOIN payment p ON p.id = o.payment_id "
                + "WHERE p.order_id = ?", Integer.class, orderId)).as("one effect").isEqualTo(1);
    }

    @Test
    void noOtherServiceCanFenceOrChargeAnOrder() {
        UUID orderId = UUID.randomUUID();
        for (String user : List.of("catalog-service", "inventory-service", "payment-service")) {
            assertThatThrownBy(() -> publish(user, "commerce.commands", "payment.fence", envelope("FenceOrder",
                    new FenceOrder(orderId, 0, 1, UUID.randomUUID(), UUID.randomUUID(), null, "FENCE_PAYMENT"))))
                    .as(user).hasStackTraceContaining("ACCESS_REFUSED");
            assertThatThrownBy(() -> publish(user, "commerce.commands", "payment.authorize", envelope(
                    "AuthorizePayment", new AuthorizePayment(orderId, UUID.randomUUID(), "AUTHORIZE_PAYMENT", 1, "k",
                            UUID.randomUUID(), AMOUNT, "USD")))).as(user).hasStackTraceContaining("ACCESS_REFUSED");
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_order_fence WHERE order_id = ?", Integer.class,
                orderId)).isZero();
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
        return await().atMost(Duration.ofSeconds(20)).until(() -> REPLIES.getOrDefault(orderId.toString(), List.of())
                .stream().filter(reply -> type.equals(reply.get("messageType").asString())).findFirst().orElse(null),
                reply -> reply != null);
    }

}
