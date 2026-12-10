package com.dcp.messaging.dlq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.dcp.messaging.broker.RabbitMqBroker;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.GetResponse;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * DLQ replay on the provisioned broker (F22, R8; docs/runbooks/dlq-replay.md): a message the consumer
 * rejected permanently is parked, then replayed to its original exchange and routing key and consumed
 * once; a message without a recoverable origin stays parked; a dry run moves nothing; and the run is
 * bounded by the depth seen at its start.
 */
class DlqReplayIT {

    private static final String QUEUE = "payment.commands.q";
    private static final String DLQ = QUEUE + ".dlq";
    private static final String KEY = "payment.fence";

    private static RabbitMqBroker broker;
    private static Connection admin;
    private static Connection order;
    private static Connection payment;

    @BeforeAll
    static void connect() throws Exception {
        broker = RabbitMqBroker.shared();
        admin = broker.connectAsAdministrator();
        order = broker.connect("order-service");
        payment = broker.connect("payment-service");
    }

    @AfterAll
    static void close() throws Exception {
        for (Connection connection : new Connection[] {admin, order, payment}) {
            connection.close();
        }
    }

    @BeforeEach
    void empty() throws Exception {
        try (Channel channel = admin.createChannel()) {
            channel.queuePurge(QUEUE);
            channel.queuePurge(DLQ);
        }
    }

    @Test
    void aRejectedMessageIsReplayedToItsOriginalRouteAndConsumedOnce() throws Exception {
        String messageId = UUID.randomUUID().toString();
        byte[] body = ("{\"messageId\":\"" + messageId + "\"}").getBytes(StandardCharsets.UTF_8);
        publishAsOrder(messageId, body);
        park();
        assertThat(depth(DLQ)).isEqualTo(1);

        ByteArrayOutputStream log = new ByteArrayOutputStream();
        DlqReplay.Result result;
        try (Channel channel = admin.createChannel()) {
            result = new DlqReplay(channel, new PrintStream(log, true, StandardCharsets.UTF_8), 10_000)
                    .replay(QUEUE, Integer.MAX_VALUE, false);
        }

        assertThat(result.replayed()).isEqualTo(1);
        assertThat(result.kept()).isZero();
        assertThat(log.toString(StandardCharsets.UTF_8)).contains(messageId, "commerce.commands/" + KEY,
                "reason=rejected");
        assertThat(depth(DLQ)).isZero();
        try (Channel channel = payment.createChannel()) {
            GetResponse replayed = awaitGet(channel, QUEUE);
            assertThat(replayed.getProps().getMessageId()).isEqualTo(messageId);
            assertThat(replayed.getEnvelope().getExchange()).isEqualTo("commerce.commands");
            assertThat(replayed.getEnvelope().getRoutingKey()).isEqualTo(KEY);
            assertThat(replayed.getBody()).isEqualTo(body);
            assertThat(replayed.getProps().getHeaders()).doesNotContainKey("x-death")
                    .containsEntry("traceparent", replayed.getProps().getHeaders().get("traceparent"));
            channel.basicAck(replayed.getEnvelope().getDeliveryTag(), false);
        }
        assertThat(depth(QUEUE)).isZero();
    }

    @Test
    void aMessageWithoutAnOriginStaysParked() throws Exception {
        try (Channel channel = admin.createChannel()) {
            channel.confirmSelect();
            channel.basicPublish("commerce.dlx", DLQ, true, new AMQP.BasicProperties.Builder()
                    .messageId(UUID.randomUUID().toString()).deliveryMode(2).build(), "{}".getBytes());
            channel.waitForConfirmsOrDie(5_000);
        }
        await().atMost(Duration.ofSeconds(5)).until(() -> depth(DLQ) == 1);

        int exit = DlqReplay.run(new String[] {QUEUE}, adminEnvironment(), quiet(), quiet());

        assertThat(exit).as("kept messages make the run fail").isEqualTo(1);
        // Kept messages are nacked back when the run ends; the broker re-readies them asynchronously.
        await().atMost(Duration.ofSeconds(5)).until(() -> depth(DLQ) == 1);
        assertThat(depth(QUEUE)).isZero();
    }

    @Test
    void aDryRunListsAndMovesNothing() throws Exception {
        for (int i = 0; i < 2; i++) {
            publishAsOrder(UUID.randomUUID().toString(), "{}".getBytes());
            park();
        }
        await().atMost(Duration.ofSeconds(5)).until(() -> depth(DLQ) == 2);

        int exit = DlqReplay.run(new String[] {QUEUE, "--dry-run"}, adminEnvironment(), quiet(), quiet());

        assertThat(exit).isZero();
        await().atMost(Duration.ofSeconds(5)).until(() -> depth(DLQ) == 2);
        assertThat(depth(QUEUE)).isZero();
    }

    @Test
    void aRunIsBoundedByMax() throws Exception {
        for (int i = 0; i < 3; i++) {
            publishAsOrder(UUID.randomUUID().toString(), "{}".getBytes());
            park();
        }
        await().atMost(Duration.ofSeconds(5)).until(() -> depth(DLQ) == 3);

        assertThat(DlqReplay.run(new String[] {QUEUE, "--max", "2"}, adminEnvironment(), quiet(), quiet())).isZero();

        assertThat(depth(DLQ)).isEqualTo(1);
        await().atMost(Duration.ofSeconds(5)).until(() -> depth(QUEUE) == 2);
    }

    @Test
    void applicationUsersCannotReadADeadLetterQueue() {
        // The tool must run as the administrator (§7.1): an application identity is refused.
        Map<String, String> env = Map.of("RABBITMQ_HOST", broker.host(), "RABBITMQ_PORT",
                String.valueOf(broker.amqpPort()), "RABBITMQ_ADMIN_USER", "payment-service",
                "RABBITMQ_ADMIN_PASSWORD", broker.passwordOf("payment-service"));
        assertThat(DlqReplay.run(new String[] {QUEUE}, env, quiet(), quiet())).isEqualTo(2);
    }

    @Test
    void usageErrorsExitWithTwo() {
        assertThat(DlqReplay.run(new String[] {}, adminEnvironment(), quiet(), quiet())).isEqualTo(2);
        assertThat(DlqReplay.run(new String[] {DLQ}, adminEnvironment(), quiet(), quiet()))
                .as("the main queue is named, not its DLQ").isEqualTo(2);
        assertThat(DlqReplay.run(new String[] {QUEUE}, Map.of(), quiet(), quiet())).isEqualTo(2);
    }

    // ---- helpers ----------------------------------------------------------------------------

    private static void publishAsOrder(String messageId, byte[] body) throws Exception {
        try (Channel channel = order.createChannel()) {
            channel.confirmSelect();
            channel.basicPublish("commerce.commands", KEY, true, new AMQP.BasicProperties.Builder()
                    .messageId(messageId).type("FenceOrder").contentType("application/json").deliveryMode(2)
                    .headers(Map.of("traceparent", "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01"))
                    .build(), body);
            channel.waitForConfirmsOrDie(5_000);
        }
    }

    /** The consumer classifies the message as permanently invalid: basic.reject without requeue. */
    private static void park() throws Exception {
        long before = depth(DLQ);
        try (Channel channel = payment.createChannel()) {
            GetResponse delivery = awaitGet(channel, QUEUE);
            channel.basicReject(delivery.getEnvelope().getDeliveryTag(), false);
        }
        await().atMost(Duration.ofSeconds(10)).until(() -> depth(DLQ) == before + 1);
    }

    private static GetResponse awaitGet(Channel channel, String queue) {
        return await().atMost(Duration.ofSeconds(10)).until(() -> channel.basicGet(queue, false), r -> r != null);
    }

    private static long depth(String queue) throws Exception {
        try (Channel channel = admin.createChannel()) {
            return channel.queueDeclarePassive(queue).getMessageCount();
        }
    }

    private static Map<String, String> adminEnvironment() {
        return Map.of("RABBITMQ_HOST", broker.host(), "RABBITMQ_PORT", String.valueOf(broker.amqpPort()),
                "RABBITMQ_ADMIN_USER", broker.adminUser(), "RABBITMQ_ADMIN_PASSWORD", broker.adminPassword());
    }

    private static PrintStream quiet() {
        return new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
    }
}
