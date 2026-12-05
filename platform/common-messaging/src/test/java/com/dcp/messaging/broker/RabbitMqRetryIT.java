package com.dcp.messaging.broker;

import static com.dcp.messaging.broker.MessagingContract.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.GetResponse;
import com.rabbitmq.client.MessageProperties;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.core.type.TypeReference;

/**
 * Broker-managed retry and dead-lettering on the single-node quorum-queue topology
 * (PROJECT_SPEC.md §7.4, §7.5, ADR-0003), using the committed configuration and policies.
 *
 * <p>Several tests also verify broker behaviour that the RabbitMQ documentation leaves open:
 * the exact delivery-limit boundary, publisher nacks on {@code reject-publish} overflow, and
 * retention of dead-lettered messages while the DLQ is full.
 */
class RabbitMqRetryIT {

    private static final String RETRIED_QUEUE = INVENTORY_COMMANDS_Q;
    private static final String RETRIED_KEY = "inventory.reserve";
    private static final long CONFIRM_TIMEOUT_MILLIS = 30_000;
    /** Scheduling slack below the configured delay; redelivery must never come materially early. */
    private static final long EARLY_TOLERANCE_MILLIS = 300;
    private static final Duration POLL = Duration.ofMillis(50);

    private static RabbitMqBroker broker;
    private static Connection admin;
    private static final Map<String, Connection> CONNECTIONS = new HashMap<>();

    @BeforeAll
    static void connect() throws Exception {
        broker = RabbitMqBroker.shared();
        admin = broker.connectAsAdministrator();
        for (String user : List.of(ORDER, INVENTORY)) {
            CONNECTIONS.put(user, broker.connect(user));
        }
    }

    @AfterAll
    static void disconnect() throws Exception {
        for (Connection connection : CONNECTIONS.values()) {
            connection.close();
        }
        CONNECTIONS.clear();
        if (admin != null) {
            admin.close();
        }
    }

    @BeforeEach
    @AfterEach
    void emptyEveryQueue() throws Exception {
        try (Channel channel = admin.createChannel()) {
            for (String queue : allQueues()) {
                channel.queuePurge(queue);
            }
        }
    }

    // =====================================================================  broker configuration

    @Test
    void brokerProvidesTheRequiredVersionAndFeatureFlags() throws Exception {
        Map<String, Object> overview = broker.managementJson("/api/overview", new TypeReference<>() { });
        assertThat(String.valueOf(overview.get("rabbitmq_version"))).startsWith("4.4.");

        List<FeatureFlag> flags = broker.managementJson("/api/feature-flags", new TypeReference<>() { });
        assertThat(flags).filteredOn(flag -> flag.name().equals("stream_queue"))
                .as("stream_queue is required for at-least-once dead-lettering")
                .singleElement()
                .extracting(FeatureFlag::state)
                .isEqualTo("enabled");
    }

    static List<String> everyQueue() {
        return allQueues();
    }

    @ParameterizedTest(name = "{0} is a single-member quorum queue with its committed policy")
    @MethodSource("everyQueue")
    void queuesAreQuorumQueuesGovernedByTheirCommittedPolicy(String queue) throws Exception {
        QueueDetails details = broker.managementJson("/api/queues/" + VHOST + "/" + queue, new TypeReference<>() { });

        assertThat(details.type()).isEqualTo(QUEUE_TYPE);
        assertThat(details.durable()).isTrue();
        assertThat(details.arguments()).containsExactlyEntriesOf(Map.of("x-queue-type", QUEUE_TYPE));
        // Single node: one Raft member, i.e. no replication (PROJECT_SPEC.md §7.5).
        assertThat(details.members()).hasSize(1);
        Map<String, Object> expected = MAIN_QUEUES.contains(queue) ? mainQueuePolicy(queue) : DEAD_LETTER_QUEUE_POLICY;
        assertThat(details.effectivePolicyDefinition()).containsExactlyInAnyOrderEntriesOf(expected);
    }

    // =====================================================================  transient failures

    @Test
    void transientFailuresAreRetriedWithLinearDelaysThenDeadLetteredAtTheDeliveryLimit() throws Exception {
        publish(ORDER, COMMANDS, RETRIED_KEY);
        List<Integer> deliveryCounts = new ArrayList<>();
        List<Long> observedDelays = new ArrayList<>();

        try (Channel channel = CONNECTIONS.get(INVENTORY).createChannel()) {
            GetResponse delivery = awaitDelivery(channel, Duration.ofSeconds(10));
            while (delivery != null) {
                deliveryCounts.add(deliveryCount(delivery));
                if (deliveryCounts.size() > DELIVERY_LIMIT + 2) {
                    fail("message was never dead-lettered; delivery counts " + deliveryCounts);
                }
                long rejectedAt = System.nanoTime();
                channel.basicReject(delivery.getEnvelope().getDeliveryTag(), true);
                delivery = awaitRedeliveryOrDeadLetter(channel);
                if (delivery != null) {
                    observedDelays.add(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - rejectedAt));
                }
            }
        }

        // delivery-limit 4 → 5 deliveries: the first plus four delayed retries (2 s, 4 s, 6 s, 8 s).
        assertThat(deliveryCounts).containsExactly(0, 1, 2, 3, 4);
        assertThat(observedDelays).hasSize(DELIVERY_LIMIT);
        for (int retry = 1; retry <= DELIVERY_LIMIT; retry++) {
            assertThat(observedDelays.get(retry - 1)).as("delay before retry %d", retry)
                    .isGreaterThanOrEqualTo(expectedRetryDelayMillis(retry) - EARLY_TOLERANCE_MILLIS);
        }
        assertDeadLettered(RETRIED_QUEUE, "delivery_limit");
    }

    @Test
    void aConsumerThatDiesWithUnacknowledgedDeliveriesCountsAsAFailedDelivery() throws Exception {
        publish(ORDER, COMMANDS, RETRIED_KEY);
        Channel crashing = CONNECTIONS.get(INVENTORY).createChannel();
        assertThat(awaitDelivery(crashing, Duration.ofSeconds(10))).isNotNull();
        long closedAt = System.nanoTime();
        crashing.close(); // channel termination with a pending (unacknowledged) delivery

        try (Channel channel = CONNECTIONS.get(INVENTORY).createChannel()) {
            GetResponse redelivery = awaitDelivery(channel, Duration.ofSeconds(20));
            long delay = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - closedAt);
            assertThat(deliveryCount(redelivery)).isEqualTo(1);
            assertThat(delay).isGreaterThanOrEqualTo(expectedRetryDelayMillis(1) - EARLY_TOLERANCE_MILLIS);
            channel.basicAck(redelivery.getEnvelope().getDeliveryTag(), false);
        }
    }

    @Test
    void nackRequeueIsDelayedButDoesNotCountTowardsTheDeliveryLimit() throws Exception {
        publish(ORDER, COMMANDS, RETRIED_KEY);
        try (Channel channel = CONNECTIONS.get(INVENTORY).createChannel()) {
            GetResponse delivery = awaitDelivery(channel, Duration.ofSeconds(10));
            long nackedAt = System.nanoTime();
            channel.basicNack(delivery.getEnvelope().getDeliveryTag(), false, true);

            GetResponse redelivery = awaitDelivery(channel, Duration.ofSeconds(20));
            long delay = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - nackedAt);
            // delayed-retry-type=all: even a (prohibited) nack-requeue cannot hot-loop ...
            assertThat(delay).isGreaterThanOrEqualTo(DELAYED_RETRY_MIN_MILLIS - EARLY_TOLERANCE_MILLIS);
            // ... but it is not counted, which is why §7.4 requires basic.reject for failures.
            assertThat(deliveryCount(redelivery)).isZero();
            channel.basicAck(redelivery.getEnvelope().getDeliveryTag(), false);
        }
    }

    // =====================================================================  permanent failures

    @Test
    void permanentFailuresAreDeadLetteredImmediatelyWithoutRetry() throws Exception {
        publish(ORDER, COMMANDS, RETRIED_KEY);
        try (Channel channel = CONNECTIONS.get(INVENTORY).createChannel()) {
            GetResponse delivery = awaitDelivery(channel, Duration.ofSeconds(10));
            channel.basicReject(delivery.getEnvelope().getDeliveryTag(), false);
        }
        assertDeadLettered(RETRIED_QUEUE, "rejected");
    }

    // =====================================================================  at-least-once and back-pressure

    @Test
    void deadLetteringIsRetainedNotLostWhileTheDlqIsFull() throws Exception {
        String dlq = deadLetterQueue(RETRIED_QUEUE);
        fillWithAdministrator(dlq, DEAD_LETTER_QUEUE_MAX_LENGTH);
        publish(ORDER, COMMANDS, RETRIED_KEY);
        try (Channel channel = CONNECTIONS.get(INVENTORY).createChannel()) {
            GetResponse delivery = awaitDelivery(channel, Duration.ofSeconds(10));
            channel.basicReject(delivery.getEnvelope().getDeliveryTag(), false);
        }

        // The full DLQ refuses the dead letter; at-most-once dead-lettering would drop it here.
        await().during(Duration.ofSeconds(5)).atMost(Duration.ofSeconds(10))
                .until(() -> messageCount(dlq) == DEAD_LETTER_QUEUE_MAX_LENGTH);

        try (Channel channel = admin.createChannel()) {
            channel.queuePurge(dlq);
        }
        // Once there is room again, the source queue's retained copy is dead-lettered.
        assertDeadLettered(RETRIED_QUEUE, "rejected", Duration.ofSeconds(90));
    }

    @Test
    void aFullMainQueueRejectsFurtherPublishesBackToThePublisher() throws Exception {
        try (Channel channel = CONNECTIONS.get(ORDER).createChannel()) {
            channel.confirmSelect();
            byte[] body = body(RETRIED_KEY);
            for (int i = 0; i < MAIN_QUEUE_MAX_LENGTH; i++) {
                channel.basicPublish(COMMANDS, RETRIED_KEY, true, MessageProperties.PERSISTENT_TEXT_PLAIN, body);
            }
            assertThat(channel.waitForConfirms(CONFIRM_TIMEOUT_MILLIS)).as("all messages up to max-length").isTrue();

            channel.basicPublish(COMMANDS, RETRIED_KEY, true, MessageProperties.PERSISTENT_TEXT_PLAIN, body);
            // overflow=reject-publish: the outbox relay must see a negative confirm and retry later (§7.3).
            assertThat(channel.waitForConfirms(CONFIRM_TIMEOUT_MILLIS)).as("publish beyond max-length").isFalse();
        }
        assertThat(messageCount(RETRIED_QUEUE)).isEqualTo(MAIN_QUEUE_MAX_LENGTH);
    }

    // =====================================================================  helpers

    private static void publish(String user, String exchange, String routingKey) throws Exception {
        try (Channel channel = CONNECTIONS.get(user).createChannel()) {
            channel.confirmSelect();
            channel.basicPublish(exchange, routingKey, true, MessageProperties.PERSISTENT_TEXT_PLAIN, body(routingKey));
            channel.waitForConfirmsOrDie(CONFIRM_TIMEOUT_MILLIS);
        }
    }

    private static void fillWithAdministrator(String queue, int count) throws Exception {
        try (Channel channel = admin.createChannel()) {
            channel.confirmSelect();
            byte[] body = body("filler");
            for (int i = 0; i < count; i++) {
                channel.basicPublish("", queue, true, MessageProperties.PERSISTENT_TEXT_PLAIN, body);
            }
            channel.waitForConfirmsOrDie(CONFIRM_TIMEOUT_MILLIS);
        }
        assertThat(messageCount(queue)).isEqualTo(count);
    }

    private static GetResponse awaitDelivery(Channel channel, Duration timeout) {
        AtomicReference<GetResponse> delivery = new AtomicReference<>();
        await().atMost(timeout).pollInterval(POLL)
                .until(() -> {
                    delivery.set(channel.basicGet(RETRIED_QUEUE, false));
                    return delivery.get() != null;
                });
        return delivery.get();
    }

    /** Returns the next redelivery, or {@code null} once the broker has dead-lettered the message. */
    private static GetResponse awaitRedeliveryOrDeadLetter(Channel channel) {
        AtomicReference<GetResponse> delivery = new AtomicReference<>();
        await().atMost(Duration.ofMillis(DELAYED_RETRY_MAX_MILLIS).plusSeconds(15)).pollInterval(POLL)
                .until(() -> {
                    delivery.set(channel.basicGet(RETRIED_QUEUE, false));
                    return delivery.get() != null || messageCount(deadLetterQueue(RETRIED_QUEUE)) > 0;
                });
        return delivery.get();
    }

    private static int deliveryCount(GetResponse delivery) {
        Map<String, Object> headers = delivery.getProps().getHeaders();
        Object count = headers == null ? null : headers.get("x-delivery-count");
        return count == null ? 0 : ((Number) count).intValue();
    }

    private static void assertDeadLettered(String sourceQueue, String reason) throws Exception {
        assertDeadLettered(sourceQueue, reason, Duration.ofSeconds(15));
    }

    private static void assertDeadLettered(String sourceQueue, String reason, Duration timeout) throws Exception {
        String dlq = deadLetterQueue(sourceQueue);
        await().atMost(timeout).pollInterval(Duration.ofMillis(200)).until(() -> messageCount(dlq) == 1);
        try (Channel channel = admin.createChannel()) {
            GetResponse deadLetter = channel.basicGet(dlq, true);
            assertThat(deadLetter.getEnvelope().getRoutingKey()).isEqualTo(dlq);
            List<?> xDeath = (List<?>) deadLetter.getProps().getHeaders().get("x-death");
            assertThat(xDeath).hasSize(1);
            Map<?, ?> death = (Map<?, ?>) xDeath.get(0);
            assertThat(String.valueOf(death.get("queue"))).isEqualTo(sourceQueue);
            assertThat(String.valueOf(death.get("reason"))).isEqualTo(reason);
        }
        // The source copy is settled only after the DLQ confirmed it (at-least-once).
        await().atMost(Duration.ofSeconds(10)).until(() -> messageCount(sourceQueue) == 0);
        assertThat(messageCount(dlq)).isZero();
    }

    private static long messageCount(String queue) throws Exception {
        try (Channel channel = admin.createChannel()) {
            return channel.queueDeclarePassive(queue).getMessageCount();
        }
    }

    private static byte[] body(String routingKey) {
        return ("{\"test\":\"retry\",\"routingKey\":\"" + routingKey + "\"}").getBytes(StandardCharsets.UTF_8);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record FeatureFlag(String name, String state) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record QueueDetails(String name, String type, boolean durable, Map<String, Object> arguments, List<String> members,
                        @JsonProperty("effective_policy_definition") Map<String, Object> effectivePolicyDefinition) {
    }
}
