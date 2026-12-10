package com.dcp.messaging.inbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.dcp.events.MessageEnvelope;
import com.dcp.events.inventory.InventoryContracts;
import com.dcp.events.inventory.InventoryMessages.FenceOrder;
import com.dcp.messaging.broker.RabbitMqBroker;
import com.dcp.test.SharedContainers;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.GetResponse;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * Consumer settlement and deduplication (PROJECT_SPEC.md §7.4, §8.2) against PostgreSQL and the
 * provisioned broker: order-service publishes {@code FenceOrder} commands, the consumer reads
 * {@code inventory.commands.q} as inventory-service, and failures are parked by the broker's
 * committed policies, never republished.
 */
class InboxConsumerIT {

    private static final String QUEUE = "inventory.commands.q";
    private static final String DLQ = "inventory.commands.q.dlq";
    private static final String SCHEMA = "inbox_it";
    private static final JsonMapper JSON = JsonMapper.builder().findAndAddModules().build();

    private static HikariDataSource dataSource;
    private static CachingConnectionFactory connectionFactory;
    private static RabbitMqBroker broker;
    private static JdbcTemplate jdbc;

    private final AtomicInteger calls = new AtomicInteger();
    private volatile Consumer<MessageEnvelope<FenceOrder>> behaviour = envelope -> { };
    private SimpleMessageListenerContainer container;

    @BeforeAll
    static void infrastructure() throws Exception {
        PostgreSQLContainer postgres = SharedContainers.postgres();
        try (HikariDataSource admin = dataSource(postgres.getJdbcUrl(), postgres)) {
            new JdbcTemplate(admin).execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE; CREATE SCHEMA " + SCHEMA);
        }
        dataSource = dataSource(postgres.getJdbcUrl() + "&currentSchema=" + SCHEMA, postgres);
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute(Files.readString(Path.of("src/main/resources/db/inbox/processed_message.sql")));
        jdbc.execute("CREATE TABLE effect (order_id uuid NOT NULL)");

        broker = RabbitMqBroker.shared();
        connectionFactory = new CachingConnectionFactory(broker.host(), broker.amqpPort());
        connectionFactory.setVirtualHost("dcp");
        connectionFactory.setUsername("inventory-service");
        connectionFactory.setPassword(broker.passwordOf("inventory-service"));
    }

    @AfterAll
    static void close() {
        connectionFactory.destroy();
        dataSource.close();
    }

    @BeforeEach
    void start() throws Exception {
        jdbc.update("DELETE FROM processed_message");
        jdbc.update("DELETE FROM effect");
        try (Connection connection = broker.connectAsAdministrator(); Channel channel = connection.createChannel()) {
            channel.queuePurge(QUEUE);
            channel.queuePurge(DLQ);
        }
        InboxHandlers handlers = new InboxHandlers().on(InventoryContracts.FENCE_ORDER, envelope -> {
            calls.incrementAndGet();
            jdbc.update("INSERT INTO effect (order_id) VALUES (?)", envelope.payload().orderId());
            behaviour.accept(envelope);
        });
        InboxDispatcher dispatcher = new InboxDispatcher(handlers, jdbc,
                new TransactionTemplate(new DataSourceTransactionManager(dataSource)), JSON, "inventory-service",
                null);
        container = container(QUEUE, dispatcher);
        container.start();
    }

    @AfterEach
    void stop() {
        container.stop();
    }

    @Test
    void aMessageDeliveredTwiceHasOneEffect() throws Exception {
        UUID orderId = UUID.randomUUID();
        byte[] body = fenceEnvelope(UUID.randomUUID(), orderId, "FenceOrder", 1);

        publish("inventory.fence", body);
        publish("inventory.fence", body);

        await().atMost(Duration.ofSeconds(10)).until(() -> queueIsEmpty(QUEUE));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM effect WHERE order_id = ?", Integer.class, orderId))
                .isEqualTo(1);
        assertThat(calls).hasValue(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM processed_message", Integer.class)).isEqualTo(1);
    }

    @Test
    void aTransientFailureRollsBackAndIsRedeliveredByTheBroker() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        behaviour = envelope -> {
            if (attempts.incrementAndGet() == 1) {
                throw new IllegalStateException("database briefly unavailable");
            }
        };
        UUID orderId = UUID.randomUUID();
        publish("inventory.fence", fenceEnvelope(UUID.randomUUID(), orderId, "FenceOrder", 1));

        // The broker delays the first redelivery by delayed-retry-min (2 s).
        await().atMost(Duration.ofSeconds(20)).until(() -> attempts.get() == 2 && queueIsEmpty(QUEUE));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM effect WHERE order_id = ?", Integer.class, orderId))
                .as("the failed attempt's effect was rolled back").isEqualTo(1);
        assertThat(messageCount(DLQ)).isZero();
    }

    @Test
    void aPermanentFailureIsDeadLetteredWithoutEffect() throws Exception {
        behaviour = envelope -> {
            throw new PermanentMessageException("invalid lines");
        };
        UUID messageId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        publish("inventory.fence", fenceEnvelope(messageId, orderId, "FenceOrder", 1));

        GetResponse parked = awaitDeadLetter();
        assertThat(parked.getProps().getMessageId()).isEqualTo(messageId.toString());
        assertThat(deathReason(parked)).isEqualTo("rejected");
        assertThat(calls).hasValue(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM effect", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM processed_message", Integer.class)).isZero();
    }

    @Test
    void unknownTypesUnsupportedVersionsAndMalformedBodiesAreDeadLettered() throws Exception {
        publish("inventory.fence", fenceEnvelope(UUID.randomUUID(), UUID.randomUUID(), "SomethingElse", 1));
        publish("inventory.fence", fenceEnvelope(UUID.randomUUID(), UUID.randomUUID(), "FenceOrder", 2));
        publish("inventory.fence", "{not json".getBytes());

        await().atMost(Duration.ofSeconds(10)).until(() -> messageCount(DLQ) == 3);
        assertThat(calls).hasValue(0);
    }

    @Test
    void aTypeIsTrustedOnlyOnItsContractRoutingKey() throws Exception {
        // A FenceOrder envelope that arrives under a business-command key is never applied as a fence.
        publish("inventory.reserve", fenceEnvelope(UUID.randomUUID(), UUID.randomUUID(), "FenceOrder", 1));

        GetResponse parked = awaitDeadLetter();
        assertThat(deathReason(parked)).isEqualTo("rejected");
        assertThat(calls).hasValue(0);
    }

    @Test
    void aMissingQueueStopsTheConsumerFromStarting() {
        SimpleMessageListenerContainer missing = container("inventory.no-such.q",
                new InboxDispatcher(new InboxHandlers(), jdbc,
                        new TransactionTemplate(new DataSourceTransactionManager(dataSource)), JSON, "x", null));
        try {
            assertThatThrownBy(missing::start).isNotNull();
            // The container stops itself on a separate abort thread after start() reports the failure.
            await().atMost(Duration.ofSeconds(10)).until(() -> !missing.isRunning());
        } finally {
            missing.stop();
        }
    }

    @Test
    void aSelfTransactedHandlerRunsWithNoTransactionAndIsRecordedOnlyAfterItReturns() throws Exception {
        UUID messageId = UUID.randomUUID();
        AtomicInteger runs = new AtomicInteger();
        List<String> observed = new java.util.concurrent.CopyOnWriteArrayList<>();
        AtomicReference<RuntimeException> failure = new AtomicReference<>();
        InboxHandlers handlers = new InboxHandlers().onSelfTransacted(InventoryContracts.FENCE_ORDER, envelope -> {
            runs.incrementAndGet();
            observed.add("transaction=" + TransactionSynchronizationManager.isActualTransactionActive());
            observed.add("idleInTransaction=" + jdbc.queryForObject("""
                    SELECT count(*) FROM pg_stat_activity
                    WHERE datname = current_database() AND state LIKE 'idle in transaction%'
                    """, Integer.class));
            observed.add("recorded=" + jdbc.queryForObject(
                    "SELECT count(*) FROM processed_message WHERE message_id = ?", Integer.class, messageId));
            RuntimeException next = failure.getAndSet(null);
            if (next != null) {
                throw next;
            }
        });
        io.micrometer.core.instrument.simple.SimpleMeterRegistry meters =
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        InboxDispatcher dispatcher = new InboxDispatcher(handlers, jdbc,
                new TransactionTemplate(new DataSourceTransactionManager(dataSource)), JSON, "inventory-service",
                meters);
        org.springframework.amqp.core.Message message = delivered(fenceEnvelope(messageId, UUID.randomUUID(),
                "FenceOrder", 1));
        message.getMessageProperties().setConsumerQueue("inventory.commands.q");

        failure.set(new IllegalStateException("SMTP briefly unavailable"));
        assertThat(dispatcher.process(message)).isEqualTo(Settlement.RETRY);
        failure.set(new PermanentMessageException("undeliverable"));
        assertThat(dispatcher.process(message)).isEqualTo(Settlement.REJECT);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM processed_message", Integer.class))
                .as("a failed handler leaves no inbox row, so a redelivery reaches it again").isZero();

        assertThat(dispatcher.process(message)).isEqualTo(Settlement.ACK);
        assertThat(dispatcher.process(message)).isEqualTo(Settlement.ACK);

        assertThat(runs).as("the duplicate after success is skipped").hasValue(3);
        assertThat(observed).containsExactly(
                "transaction=false", "idleInTransaction=0", "recorded=0",
                "transaction=false", "idleInTransaction=0", "recorded=0",
                "transaction=false", "idleInTransaction=0", "recorded=0");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM processed_message WHERE message_id = ?", Integer.class,
                messageId)).isEqualTo(1);

        // PROJECT_SPEC.md §10: messages_consumed_total{queue,outcome} and idempotent_duplicates_total.
        for (String outcome : List.of("retry", "rejected", "processed", "duplicate")) {
            assertThat(meters.get("messages_consumed").tags("queue", "inventory.commands.q", "consumer",
                    "inventory-service", "type", "FenceOrder", "outcome", outcome).counter().count())
                    .as(outcome).isEqualTo(1.0);
        }
        assertThat(meters.get("idempotent_duplicates").tags("consumer", "inventory-service", "type", "FenceOrder")
                .counter().count()).isEqualTo(1.0);
    }

    private static org.springframework.amqp.core.Message delivered(byte[] body) {
        org.springframework.amqp.core.MessageProperties properties = new org.springframework.amqp.core.MessageProperties();
        properties.setReceivedExchange("commerce.commands");
        properties.setReceivedRoutingKey("inventory.fence");
        return new org.springframework.amqp.core.Message(body, properties);
    }

    private static SimpleMessageListenerContainer container(String queue, InboxDispatcher dispatcher) {
        SimpleMessageListenerContainer container = new SimpleMessageListenerContainer(connectionFactory);
        container.setQueueNames(queue);
        container.setAcknowledgeMode(AcknowledgeMode.MANUAL);
        container.setDefaultRequeueRejected(false);
        container.setMissingQueuesFatal(true);
        container.setMessageListener(dispatcher);
        return container;
    }

    private static byte[] fenceEnvelope(UUID messageId, UUID orderId, String type, int version) {
        FenceOrder fence = new FenceOrder(orderId, 0, 1, UUID.randomUUID(), UUID.randomUUID(), null, "FENCE_INVENTORY");
        MessageEnvelope<FenceOrder> envelope = new MessageEnvelope<>(messageId, type, version, Instant.now(),
                "order-service", UUID.randomUUID(), null, "Order", orderId.toString(), null, fence);
        return JSON.writeValueAsBytes(envelope);
    }

    /** Publishes as order-service; the AMQP message id mirrors the envelope's, as the outbox relay does. */
    private static void publish(String routingKey, byte[] body) throws Exception {
        String messageId;
        try {
            messageId = JSON.readTree(body).path("messageId").asString(UUID.randomUUID().toString());
        } catch (RuntimeException malformed) {
            messageId = UUID.randomUUID().toString();
        }
        try (Connection connection = broker.connect("order-service"); Channel channel = connection.createChannel()) {
            channel.confirmSelect();
            AMQP.BasicProperties properties = new AMQP.BasicProperties.Builder()
                    .messageId(messageId).contentType("application/json").deliveryMode(2).build();
            channel.basicPublish("commerce.commands", routingKey, true, properties, body);
            channel.waitForConfirmsOrDie(5_000);
        }
    }

    private static GetResponse awaitDeadLetter() throws Exception {
        await().atMost(Duration.ofSeconds(10)).until(() -> messageCount(DLQ) == 1);
        try (Connection connection = broker.connectAsAdministrator(); Channel channel = connection.createChannel()) {
            return channel.basicGet(DLQ, true);
        }
    }

    @SuppressWarnings("unchecked")
    private static String deathReason(GetResponse response) {
        List<Map<String, Object>> deaths = (List<Map<String, Object>>) response.getProps().getHeaders().get("x-death");
        return String.valueOf(deaths.get(0).get("reason"));
    }

    private static boolean queueIsEmpty(String queue) throws Exception {
        return messageCount(queue) == 0;
    }

    private static long messageCount(String queue) throws Exception {
        try (Connection connection = broker.connectAsAdministrator(); Channel channel = connection.createChannel()) {
            return channel.queueDeclarePassive(queue).getMessageCount();
        }
    }

    private static HikariDataSource dataSource(String url, PostgreSQLContainer postgres) {
        HikariDataSource source = new HikariDataSource();
        source.setJdbcUrl(url);
        source.setUsername(postgres.getUsername());
        source.setPassword(postgres.getPassword());
        source.setMaximumPoolSize(4);
        return source;
    }
}
