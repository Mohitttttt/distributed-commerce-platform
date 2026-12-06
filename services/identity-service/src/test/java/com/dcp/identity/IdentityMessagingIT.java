package com.dcp.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.dcp.messaging.broker.RabbitMqBroker;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.GetResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@code UserRegistered} (Phase 6, ADR-0009): written in the registration transaction and relayed
 * under identity-service's own broker identity to {@code commerce.events/identity.user-registered},
 * which the committed topology binds to {@code notification.events.q}.
 */
class IdentityMessagingIT extends IdentityIntegrationTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void aRegistrationIsPublishedOnceToNotification() throws Exception {
        String email = uniqueEmail();
        http.post("/api/v1/auth/register", Http.json("email", email, "password", GOOD_PASSWORD)).assertStatus(202);
        http.post("/api/v1/auth/register", Http.json("email", email.toUpperCase(), "password", GOOD_PASSWORD))
                .assertStatus(202);
        String userId = jdbc.queryForObject("SELECT id::text FROM users WHERE email = ?", String.class, email);

        await().atMost(Duration.ofSeconds(20)).until(() -> jdbc.queryForObject(
                "SELECT count(*) FROM outbox_message WHERE aggregate_id = ? AND published_at IS NOT NULL",
                Integer.class, userId) == 1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_message WHERE aggregate_id = ?", Integer.class,
                userId)).as("a repeated registration emits nothing").isOne();

        List<JsonNode> received = drainFor(userId);
        assertThat(received).hasSize(1);
        JsonNode envelope = received.getFirst();
        assertThat(envelope.get("messageType").asString()).isEqualTo("UserRegistered");
        assertThat(envelope.get("producer").asString()).isEqualTo("identity-service");
        assertThat(envelope.get("_routingKey").asString()).isEqualTo("identity.user-registered");
        assertThat(envelope.at("/payload/email").asString()).isEqualTo(email);
        assertThat(envelope.at("/payload/userId").asString()).isEqualTo(userId);
    }

    @Test
    void identityCannotPublishAnyOtherEvent() {
        assertThatThrownBy(() -> {
            try (Connection connection = RabbitMqBroker.shared().connect("identity-service");
                 Channel channel = connection.createChannel()) {
                channel.confirmSelect();
                channel.basicPublish("commerce.events", "order.confirmed", true, new AMQP.BasicProperties(),
                        "{}".getBytes(StandardCharsets.UTF_8));
                channel.waitForConfirmsOrDie(5_000);
            }
        }).hasStackTraceContaining("ACCESS_REFUSED");
    }

    /** Reads notification.events.q as notification-service until this user's event is found. */
    private static List<JsonNode> drainFor(String userId) throws Exception {
        List<JsonNode> mine = new ArrayList<>();
        try (Connection connection = RabbitMqBroker.shared().connect("notification-service");
             Channel channel = connection.createChannel()) {
            long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
            while (System.nanoTime() < deadline) {
                GetResponse response = channel.basicGet("notification.events.q", true);
                if (response == null) {
                    if (!mine.isEmpty()) {
                        break;
                    }
                    Thread.sleep(100);
                    continue;
                }
                JsonNode envelope = JSON.readTree(response.getBody());
                if (userId.equals(envelope.get("aggregateId").asString())) {
                    ((tools.jackson.databind.node.ObjectNode) envelope).put("_routingKey",
                            response.getEnvelope().getRoutingKey());
                    mine.add(envelope);
                }
            }
        }
        return mine;
    }
}
