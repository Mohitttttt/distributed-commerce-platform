package com.dcp.messaging.broker;

import static com.dcp.messaging.broker.MessagingContract.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.fail;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.rabbitmq.client.AMQP;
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
import java.util.UUID;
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
 * <p>Tests marked "Gate Gn" assert behaviour the RabbitMQ documentation does not fully pin down.
 * They are the pending verification gates of ADR-0003. If one fails, never loosen the assertion:
 * record the observed behaviour and return the decision to the architect.
 */
class RabbitMqRetryIT {

    private static final String RETRIED_QUEUE = INVENTORY_COMMANDS_Q;
    private static final String RETRIED_KEY = "inventory.reserve";
    private static final long CONFIRM_TIMEOUT_MILLIS = 30_000;
    /** Scheduling slack below the configured delay; redelivery must never come materially early. */
    private static final long EARLY_TOLERANCE_MILLIS = 300;
    private static final Duration POLL = Duration.ofMillis(50);
    /**
     * Observed on RabbitMQ 4.4.1 (2026-12-06): a quorum queue with overflow=reject-publish accepts
     * exactly one message beyond its limit and refuses publishes from then on.
     */
    private static final int REJECT_PUBLISH_OVERSHOOT = 1;
    /**
     * Observed on RabbitMQ 4.4.1: while at-least-once dead letters cannot be forwarded (no route or a
     * full target), the dead-letter worker re-checks every ~180 s ("Cannot forward …" → "Discovered a
     * route …" logged 3 min apart); releases were observed 156–169 s after recovery. Observed, not
     * a documented bound: the window leaves margin above one cycle.
     */
    private static final Duration DEAD_LETTER_REROUTE_WINDOW = Duration.ofSeconds(240);
    /** Management statistics refresh interval is ~5 s. */
    private static final Duration STATS_LAG = Duration.ofSeconds(15);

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

    /** Gate G4 (ADR-0003). */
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

    /** Gate G5 (ADR-0003). */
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

    /** Gate G1 (ADR-0003): the exact delivery-limit boundary. */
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

    /** Gate G3 (ADR-0003), full DLQ. */
    @Test
    void deadLetteringIsRetainedNotLostWhileTheDlqIsFull() throws Exception {
        String dlq = deadLetterQueue(RETRIED_QUEUE);
        // "Full" means refusing publishes, which starts only once the queue is over its limit.
        long fullCount = fillUntilRefused(dlq, DEAD_LETTER_QUEUE_MAX_LENGTH);
        assertThat(fullCount).isEqualTo(DEAD_LETTER_QUEUE_MAX_LENGTH + REJECT_PUBLISH_OVERSHOOT);
        String messageId = publish(ORDER, COMMANDS, RETRIED_KEY);
        rejectWithoutRequeue(messageId);

        // The full DLQ refuses the dead letter; at-most-once dead-lettering would drop it here.
        assertRetainedAsPendingDeadLetter(dlq, fullCount);

        try (Channel channel = admin.createChannel()) {
            channel.queuePurge(dlq);
        }
        // Once there is room again, the broker's retained copy of that same message is dead-lettered.
        assertThat(assertDeadLettered(RETRIED_QUEUE, "rejected", DEAD_LETTER_REROUTE_WINDOW)).isEqualTo(messageId);
        await().atMost(STATS_LAG).pollInterval(Duration.ofMillis(500)).until(() -> pendingDeadLetters(RETRIED_QUEUE) == 0);
    }

    /** Gate G3 (ADR-0003), unroutable DLQ: the broker must keep retrying, not drop the dead letter. */
    @Test
    void deadLetteringIsRetainedNotLostWhileTheDlqIsUnroutable() throws Exception {
        String dlq = deadLetterQueue(RETRIED_QUEUE);
        try (Channel channel = admin.createChannel()) {
            channel.queueUnbind(dlq, DLX, dlq);
        }
        String messageId;
        try {
            messageId = publish(ORDER, COMMANDS, RETRIED_KEY);
            rejectWithoutRequeue(messageId);
            // Unroutable: at-most-once dead-lettering would drop the message silently here.
            assertRetainedAsPendingDeadLetter(dlq, 0);
        } finally {
            try (Channel channel = admin.createChannel()) {
                channel.queueBind(dlq, DLX, dlq);
            }
        }
        // Once the route exists again, the broker's retained copy of that same message is dead-lettered.
        assertThat(assertDeadLettered(RETRIED_QUEUE, "rejected", DEAD_LETTER_REROUTE_WINDOW)).isEqualTo(messageId);
        await().atMost(STATS_LAG).pollInterval(Duration.ofMillis(500)).until(() -> pendingDeadLetters(RETRIED_QUEUE) == 0);
    }

    /** Gate G2 (ADR-0003), count limit: negative publisher confirm on reject-publish overflow. */
    @Test
    void aMainQueueAtItsMessageCountLimitRejectsFurtherPublishesBackToThePublisher() throws Exception {
        try (Channel channel = CONNECTIONS.get(ORDER).createChannel()) {
            channel.confirmSelect();
            byte[] body = body(RETRIED_KEY);
            for (int i = 0; i < MAIN_QUEUE_MAX_LENGTH; i++) {
                channel.basicPublish(COMMANDS, RETRIED_KEY, true, MessageProperties.PERSISTENT_TEXT_PLAIN, body);
            }
            assertThat(channel.waitForConfirms(CONFIRM_TIMEOUT_MILLIS)).as("all messages up to max-length").isTrue();

            // reject-publish is not strict: exactly REJECT_PUBLISH_OVERSHOOT more publishes are accepted
            // (one at a time, each confirmed), then the next one must be nacked (§7.3: outbox retries).
            for (int i = 0; i < REJECT_PUBLISH_OVERSHOOT; i++) {
                channel.basicPublish(COMMANDS, RETRIED_KEY, true, MessageProperties.PERSISTENT_TEXT_PLAIN, body);
                assertThat(channel.waitForConfirms(CONFIRM_TIMEOUT_MILLIS)).as("documented overshoot").isTrue();
            }
            channel.basicPublish(COMMANDS, RETRIED_KEY, true, MessageProperties.PERSISTENT_TEXT_PLAIN, body);
            assertThat(channel.waitForConfirms(CONFIRM_TIMEOUT_MILLIS)).as("publish beyond max-length").isFalse();
        }
        assertThat(messageCount(RETRIED_QUEUE)).isEqualTo(MAIN_QUEUE_MAX_LENGTH + REJECT_PUBLISH_OVERSHOOT);
    }

    /**
     * Gate G2 (ADR-0003), byte limit: 100 KiB messages reach {@code max-length-bytes} (32 MiB) after
     * ~328 messages, long before the 20 000-message count limit, so only the byte limit can reject.
     */
    @Test
    void aMainQueueAtItsByteLimitRejectsFurtherPublishesBackToThePublisher() throws Exception {
        int messageSize = 100 * 1024;
        int fitsWithinLimit = MAIN_QUEUE_MAX_LENGTH_BYTES / messageSize; // 327
        int attempts = fitsWithinLimit + 50;                               // ~5 MiB beyond the limit
        byte[] body = new byte[messageSize];
        int accepted = 0;
        boolean rejected = false;
        try (Channel channel = CONNECTIONS.get(ORDER).createChannel()) {
            channel.confirmSelect();
            for (int i = 0; i < attempts && !rejected; i++) {
                channel.basicPublish(COMMANDS, RETRIED_KEY, true, MessageProperties.PERSISTENT_BASIC, body);
                if (channel.waitForConfirms(CONFIRM_TIMEOUT_MILLIS)) {
                    accepted++;
                } else {
                    rejected = true;
                }
            }
        }

        assertThat(rejected).as("a publish beyond max-length-bytes must be nacked").isTrue();
        assertThat(accepted).as("must not reject before the byte limit is reached")
                .isGreaterThanOrEqualTo(fitsWithinLimit)
                .isLessThan(MAIN_QUEUE_MAX_LENGTH);
        assertThat(messageCount(RETRIED_QUEUE)).isEqualTo(accepted);
    }

    /** Gate G6 (ADR-0003): max_message_size is enforced; an oversize publish is refused, not queued. */
    @Test
    void messagesAboveTheMaximumSizeAreRefusedAndNeverQueued() throws Exception {
        Channel channel = CONNECTIONS.get(ORDER).createChannel();
        channel.confirmSelect();
        byte[] oversize = new byte[MAX_MESSAGE_SIZE_BYTES + 1];

        Throwable thrown = catchThrowable(() -> {
            channel.basicPublish(COMMANDS, RETRIED_KEY, true, MessageProperties.PERSISTENT_BASIC, oversize);
            channel.waitForConfirmsOrDie(CONFIRM_TIMEOUT_MILLIS);
        });

        assertThat(thrown).as("oversize publish must fail").isNotNull();
        assertThat(channel.getCloseReason()).isNotNull();
        assertThat(channel.getCloseReason().getReason()).isInstanceOfSatisfying(AMQP.Channel.Close.class,
                close -> assertThat(close.getReplyCode()).isEqualTo(AMQP.PRECONDITION_FAILED));
        assertThat(messageCount(RETRIED_QUEUE)).isZero();
    }

    // =====================================================================  helpers

    /** Publishes one message with a unique message id and returns that id. */
    private static String publish(String user, String exchange, String routingKey) throws Exception {
        String messageId = UUID.randomUUID().toString();
        AMQP.BasicProperties properties = MessageProperties.PERSISTENT_TEXT_PLAIN.builder().messageId(messageId).build();
        try (Channel channel = CONNECTIONS.get(user).createChannel()) {
            channel.confirmSelect();
            channel.basicPublish(exchange, routingKey, true, properties, body(routingKey));
            channel.waitForConfirmsOrDie(CONFIRM_TIMEOUT_MILLIS);
        }
        return messageId;
    }

    /** Consumes the message with {@code messageId} and settles it as a permanent failure. */
    private static void rejectWithoutRequeue(String messageId) throws Exception {
        try (Channel channel = CONNECTIONS.get(INVENTORY).createChannel()) {
            GetResponse delivery = awaitDelivery(channel, Duration.ofSeconds(10));
            assertThat(delivery.getProps().getMessageId()).isEqualTo(messageId);
            channel.basicReject(delivery.getEnvelope().getDeliveryTag(), false);
        }
    }

    /**
     * While the dead letter cannot be delivered, the broker must hold it as a pending at-least-once
     * dead letter in the source queue ({@code messages_dlx}, observed on RabbitMQ 4.4.1), it must not
     * be redelivered to consumers, and it must not reach the DLQ.
     */
    private static void assertRetainedAsPendingDeadLetter(String dlq, long dlqCount) throws Exception {
        await().atMost(STATS_LAG).pollInterval(Duration.ofMillis(500))
                .until(() -> pendingDeadLetters(RETRIED_QUEUE) == 1);
        try (Channel channel = CONNECTIONS.get(INVENTORY).createChannel()) {
            await().during(Duration.ofSeconds(5)).atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(250))
                    .until(() -> {
                        GetResponse redelivered = channel.basicGet(RETRIED_QUEUE, false);
                        if (redelivered != null) {
                            fail("rejected message was redelivered: " + redelivered.getProps().getMessageId());
                        }
                        return messageCount(dlq) == dlqCount && pendingDeadLetters(RETRIED_QUEUE) == 1;
                    });
        }
    }

    /** Dead letters retained in {@code queue} awaiting confirmation from the DLX target. */
    private static long pendingDeadLetters(String queue) throws Exception {
        QueueDetails details = broker.managementJson("/api/queues/" + VHOST + "/" + queue, new TypeReference<>() { });
        return details.messagesDlx();
    }

    /**
     * Fills {@code queue} with the administrator until the broker refuses a publish: first {@code limit}
     * messages in one confirmed batch, then one at a time. Returns the resulting queue length.
     */
    private static long fillUntilRefused(String queue, int limit) throws Exception {
        byte[] body = body("filler");
        try (Channel channel = admin.createChannel()) {
            channel.confirmSelect();
            for (int i = 0; i < limit; i++) {
                channel.basicPublish("", queue, true, MessageProperties.PERSISTENT_TEXT_PLAIN, body);
            }
            channel.waitForConfirmsOrDie(CONFIRM_TIMEOUT_MILLIS);
            for (int extra = 0; extra <= 10; extra++) {
                channel.basicPublish("", queue, true, MessageProperties.PERSISTENT_TEXT_PLAIN, body);
                if (!channel.waitForConfirms(CONFIRM_TIMEOUT_MILLIS)) {
                    return messageCount(queue);
                }
            }
        }
        return fail("queue " + queue + " never refused a publish");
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

    private static String assertDeadLettered(String sourceQueue, String reason) throws Exception {
        return assertDeadLettered(sourceQueue, reason, Duration.ofSeconds(15));
    }

    /**
     * Asserts that the message from {@code sourceQueue} reached its DLQ with {@code reason} and that
     * the source queue drained; returns its message id. At-least-once dead-lettering may deliver
     * duplicate copies (PROJECT_SPEC.md §7.4), so every copy present is accepted as long as all of them
     * are the same message with the expected death record.
     */
    private static String assertDeadLettered(String sourceQueue, String reason, Duration timeout) throws Exception {
        String dlq = deadLetterQueue(sourceQueue);
        await().atMost(timeout).pollInterval(Duration.ofMillis(200)).until(() -> messageCount(dlq) >= 1);
        await().atMost(Duration.ofSeconds(10)).until(() -> messageCount(sourceQueue) == 0);

        List<String> messageIds = new ArrayList<>();
        try (Channel channel = admin.createChannel()) {
            GetResponse deadLetter;
            while ((deadLetter = channel.basicGet(dlq, true)) != null) {
                assertThat(deadLetter.getEnvelope().getRoutingKey()).isEqualTo(dlq);
                List<?> xDeath = (List<?>) deadLetter.getProps().getHeaders().get("x-death");
                assertThat(xDeath).as("death record of this copy").hasSize(1);
                Map<?, ?> death = (Map<?, ?>) xDeath.get(0);
                assertThat(String.valueOf(death.get("queue"))).isEqualTo(sourceQueue);
                assertThat(String.valueOf(death.get("reason"))).isEqualTo(reason);
                // A property of this copy (one death in its history), not proof of a single delivery.
                assertThat(((Number) death.get("count")).longValue()).isEqualTo(1L);
                messageIds.add(deadLetter.getProps().getMessageId());
            }
        }
        assertThat(messageIds).as("dead-letter copies (duplicates allowed)").isNotEmpty();
        assertThat(messageIds).as("all copies must be the same message").containsOnly(messageIds.get(0));
        return messageIds.get(0);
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
                        @JsonProperty("effective_policy_definition") Map<String, Object> effectivePolicyDefinition,
                        @JsonProperty("messages_dlx") long messagesDlx) {
    }
}
