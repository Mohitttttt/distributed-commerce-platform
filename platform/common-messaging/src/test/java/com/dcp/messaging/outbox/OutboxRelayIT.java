package com.dcp.messaging.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dcp.events.Exchanges;
import com.dcp.events.MessageContract;
import com.dcp.events.catalog.CatalogEvents;
import com.dcp.events.catalog.ProductEventPayload;
import com.dcp.messaging.broker.RabbitMqBroker;
import com.dcp.test.SharedContainers;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.GetResponse;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The outbox relay against the real PostgreSQL and the provisioned RabbitMQ broker
 * (PROJECT_SPEC.md §7.3), publishing as {@code catalog-service} with that user's permissions.
 */
class OutboxRelayIT {

    private static final String EVENTS_QUEUE = "inventory.events.q";
    private static final String SCHEMA = "outbox_it";
    /** As configured for catalog-service: only events nobody subscribes to yet are optional. */
    private static final Set<String> OPTIONAL = Set.of("commerce.events/catalog.product-updated",
            "commerce.events/catalog.product-archived");

    private static HikariDataSource dataSource;
    private static CachingConnectionFactory connectionFactory;
    private static RabbitMqBroker broker;
    private static JdbcTemplate jdbc;
    private static TransactionTemplate transactions;
    private static final JsonMapper JSON = JsonMapper.builder().findAndAddModules().build();

    @BeforeAll
    static void infrastructure() throws Exception {
        PostgreSQLContainer postgres = SharedContainers.postgres();
        try (HikariDataSource admin = dataSource(postgres.getJdbcUrl(), postgres, 1)) {
            new JdbcTemplate(admin).execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE; CREATE SCHEMA " + SCHEMA);
        }
        dataSource = dataSource(postgres.getJdbcUrl() + "&currentSchema=" + SCHEMA, postgres, 8);
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute(Files.readString(Path.of("src/main/resources/db/outbox/outbox_message.sql")));
        transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));

        broker = RabbitMqBroker.shared();
        connectionFactory = new CachingConnectionFactory(broker.host(), broker.amqpPort());
        connectionFactory.setVirtualHost("dcp");
        connectionFactory.setUsername("catalog-service");
        connectionFactory.setPassword(broker.passwordOf("catalog-service"));
        connectionFactory.setPublisherConfirmType(CachingConnectionFactory.ConfirmType.CORRELATED);
        connectionFactory.setPublisherReturns(true);
    }

    @AfterAll
    static void close() {
        connectionFactory.destroy();
        dataSource.close();
    }

    @BeforeEach
    void emptyOutboxAndQueue() throws Exception {
        jdbc.update("DELETE FROM outbox_message");
        try (Connection connection = broker.connectAsAdministrator(); Channel channel = connection.createChannel()) {
            channel.queuePurge(EVENTS_QUEUE);
            channel.queuePurge("inventory.commands.q");
        }
    }

    @Test
    void publishesWithConfirmsAndCompletesTheRows() throws Exception {
        UUID product = UUID.randomUUID();
        List<UUID> ids = append(CatalogEvents.PRODUCT_CREATED, product, 0, 1, 2);

        OutboxRelay relay = relay(properties("relay-a", OPTIONAL));
        drain(relay);

        List<GetResponse> delivered = consume(EVENTS_QUEUE, 3);
        assertThat(delivered).extracting(r -> r.getProps().getMessageId())
                .containsExactly(ids.get(0).toString(), ids.get(1).toString(), ids.get(2).toString());
        GetResponse first = delivered.get(0);
        assertThat(first.getProps().getType()).isEqualTo("ProductCreated");
        assertThat(first.getProps().getDeliveryMode()).isEqualTo(2);
        assertThat(first.getProps().getContentType()).isEqualTo("application/json");
        JsonNode envelope = JSON.readTree(new String(first.getBody(), StandardCharsets.UTF_8));
        assertThat(envelope.get("messageId").asString()).isEqualTo(ids.get(0).toString());
        assertThat(envelope.get("producer").asString()).isEqualTo("catalog-service");
        assertThat(envelope.get("payload").get("productId").asString()).isEqualTo(product.toString());

        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_message WHERE published_at IS NOT NULL "
                + "AND claim_token IS NULL AND last_error IS NULL", Integer.class)).isEqualTo(3);
    }

    /**
     * R6 / F21: while the broker is unreachable, business transactions still commit their outbox rows;
     * the relay records the failure and keeps them pending. Once the broker is back, every row is
     * published exactly once, in each aggregate's order.
     */
    @Test
    void r6RowsWrittenWhileTheBrokerIsUnreachableStayPendingAndDrainOnceItReturns() throws Exception {
        UUID product = UUID.randomUUID();
        List<UUID> ids = new ArrayList<>(append(CatalogEvents.PRODUCT_CREATED, product, 0));

        CachingConnectionFactory unreachable = new CachingConnectionFactory("127.0.0.1", 1);
        unreachable.setVirtualHost("dcp");
        unreachable.setPublisherConfirmType(CachingConnectionFactory.ConfirmType.CORRELATED);
        unreachable.setPublisherReturns(true);
        try {
            OutboxProperties properties = properties("relay-outage", OPTIONAL);
            OutboxRelay down = new OutboxRelay(store(properties),
                    new OutboxPublisher(new RabbitTemplate(unreachable), properties.confirmTimeout()), properties, null);
            down.relayOnce();
            // The outage does not block writers: later rows of the aggregate are accepted and queue up.
            ids.addAll(append(CatalogEvents.PRODUCT_CREATED, product, 1, 2));
            down.relayOnce();
        } finally {
            unreachable.destroy();
        }

        assertThat(pending()).isEqualTo(3);
        Map<String, Object> first = jdbc.queryForMap("SELECT attempts, last_error FROM outbox_message WHERE id = ?",
                ids.get(0));
        assertThat(((Number) first.get("attempts")).intValue()).isPositive();
        assertThat((String) first.get("last_error")).isNotBlank();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_message WHERE published_at IS NOT NULL",
                Integer.class)).isZero();

        // The broker is back; the rows' retry backoff has elapsed.
        jdbc.update("UPDATE outbox_message SET next_attempt_at = now() WHERE published_at IS NULL");
        drain(relay(properties("relay-recovered", OPTIONAL)));

        List<GetResponse> delivered = consume(EVENTS_QUEUE, 3);
        assertThat(delivered).extracting(r -> r.getProps().getMessageId())
                .containsExactly(ids.get(0).toString(), ids.get(1).toString(), ids.get(2).toString());
        try (Connection connection = broker.connectAsAdministrator(); Channel channel = connection.createChannel()) {
            assertThat(channel.queueDeclarePassive(EVENTS_QUEUE).getMessageCount()).as("each published once").isZero();
        }
    }

    @Test
    void anEventNobodySubscribesToIsRecordedAsPublishedNotRetried() {
        append(CatalogEvents.PRODUCT_UPDATED, UUID.randomUUID(), 1);

        drain(relay(properties("relay-a", OPTIONAL)));

        Map<String, Object> row = jdbc.queryForMap("SELECT published_at, attempts, last_error FROM outbox_message");
        assertThat(row.get("published_at")).isNotNull();
        assertThat(row.get("attempts")).isEqualTo(0);
        assertThat((String) row.get("last_error")).startsWith("unroutable");
    }

    @Test
    void anUnroutableMessageWhereSubscribersAreRequiredIsRetriedWithBackoff() {
        append(CatalogEvents.PRODUCT_UPDATED, UUID.randomUUID(), 1);

        assertThat(relay(properties("relay-a", Set.of())).relayOnce()).isEqualTo(1);

        Map<String, Object> row = jdbc.queryForMap("SELECT published_at, attempts, last_error, claim_token, "
                + "next_attempt_at > now() AS backing_off FROM outbox_message");
        assertThat(row.get("published_at")).isNull();
        assertThat(row.get("attempts")).isEqualTo(1);
        assertThat((String) row.get("last_error")).startsWith("unroutable: 312");
        assertThat(row.get("claim_token")).isNull();
        assertThat(row.get("backing_off")).isEqualTo(true);
        // Backing off: not claimable again yet.
        assertThat(relay(properties("relay-a", Set.of())).relayOnce()).isZero();
    }

    @Test
    void aRequiredRouteThatLostItsBindingIsRetriedNotMarkedPublished() throws Exception {
        // ProductCreated has a subscriber (Inventory): if that binding disappears the event must wait.
        try (Connection connection = broker.connectAsAdministrator(); Channel channel = connection.createChannel()) {
            channel.queueUnbind(EVENTS_QUEUE, Exchanges.EVENTS, "catalog.product-created");
            try {
                append(CatalogEvents.PRODUCT_CREATED, UUID.randomUUID(), 1);
                relay(properties("relay-a", OPTIONAL)).relayOnce();

                Map<String, Object> row = jdbc.queryForMap("SELECT published_at, attempts, last_error FROM outbox_message");
                assertThat(row.get("published_at")).isNull();
                assertThat(row.get("attempts")).isEqualTo(1);
                assertThat((String) row.get("last_error")).startsWith("unroutable: 312");
            } finally {
                channel.queueBind(EVENTS_QUEUE, Exchanges.EVENTS, "catalog.product-created");
            }
        }
        // Once the binding is back and the backoff is due, the event is delivered.
        jdbc.update("UPDATE outbox_message SET next_attempt_at = now()");
        drain(relay(properties("relay-a", OPTIONAL)));
        assertThat(consume(EVENTS_QUEUE, 1)).hasSize(1);
    }

    @Test
    void optionalRoutesMustNameExchangeAndRoutingKey() {
        assertThatThrownBy(() -> properties("relay-a", Set.of("commerce.events")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(properties("relay-a", OPTIONAL).subscriberOptional("commerce.events", "catalog.product-created"))
                .isFalse();
    }

    @Test
    void aPublishTheBrokerRefusesIsNeverMarkedPublished() throws Exception {
        // catalog-service may not write inventory.fence (§7.1): the broker closes the channel.
        MessageContract<ProductEventPayload> forbidden = new MessageContract<>("FenceOrder", 1, Exchanges.COMMANDS,
                "inventory.fence", ProductEventPayload.class);
        append(forbidden, UUID.randomUUID(), 1);

        relay(properties("relay-a", OPTIONAL)).relayOnce();

        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_message WHERE published_at IS NULL",
                Integer.class)).isEqualTo(1);
        try (Connection connection = broker.connectAsAdministrator(); Channel channel = connection.createChannel()) {
            assertThat(channel.messageCount("inventory.commands.q")).isZero();
        }
    }

    @Test
    void aLaterRowOfAnAggregateWaitsUntilTheEarlierOneIsPublished() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        append(CatalogEvents.PRODUCT_CREATED, a, 1, 2);
        append(CatalogEvents.PRODUCT_CREATED, b, 1);
        OutboxStore store = store(properties("relay-a", Set.of()));

        List<ClaimedMessage> first = store.claim();
        assertThat(first).hasSize(2);
        assertThat(store(properties("relay-b", Set.of())).claim()).as("a's second row waits for its first").isEmpty();

        store.markPublished(first, null);
        assertThat(store(properties("relay-b", Set.of())).claim()).hasSize(1);
    }

    @Test
    void aStaleRelayCannotCompleteARowReclaimedAfterItsLeaseExpired() {
        append(CatalogEvents.PRODUCT_CREATED, UUID.randomUUID(), 1);
        OutboxStore stale = store(properties("relay-a", Set.of()));
        List<ClaimedMessage> staleClaim = stale.claim();
        // Lease expiry, written relative to database time (AGENTS.md §7: never sleep).
        jdbc.update("UPDATE outbox_message SET claim_expires_at = now() - interval '1 second'");

        OutboxStore fresh = store(properties("relay-b", Set.of()));
        List<ClaimedMessage> freshClaim = fresh.claim();

        assertThat(freshClaim).hasSize(1);
        assertThat(stale.markPublished(staleClaim, null)).isZero();
        assertThat(stale.markFailed(staleClaim.get(0), "late")).isZero();
        assertThat(jdbc.queryForObject("SELECT claimed_by FROM outbox_message", String.class)).isEqualTo("relay-b");
        assertThat(fresh.markPublished(freshClaim, null)).isEqualTo(1);
    }

    @Test
    void concurrentRelaysPublishEveryRowOnceAndKeepEachAggregatesOrder() throws Exception {
        int aggregates = 8;
        int perAggregate = 15;
        List<UUID> products = new ArrayList<>();
        for (int a = 0; a < aggregates; a++) {
            products.add(UUID.randomUUID());
        }
        // Interleave aggregates so each relay batch mixes them.
        for (int v = 0; v < perAggregate; v++) {
            for (UUID product : products) {
                append(CatalogEvents.PRODUCT_CREATED, product, v);
            }
        }
        int total = aggregates * perAggregate;
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> relays = new ArrayList<>();
            for (int r = 0; r < 4; r++) {
                OutboxRelay relay = relay(properties("relay-" + r, Set.of()).withBatchSize(3));
                relays.add(pool.submit(() -> {
                    start.await();
                    while (pending() > 0) {
                        relay.relayOnce();
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> relay : relays) {
                relay.get(2, TimeUnit.MINUTES);
            }
        } finally {
            pool.shutdownNow();
        }

        List<GetResponse> delivered = consume(EVENTS_QUEUE, total);
        Map<String, List<Long>> versions = new HashMap<>();
        Set<String> messageIds = new HashSet<>();
        for (GetResponse response : delivered) {
            JsonNode payload = JSON.readTree(new String(response.getBody(), StandardCharsets.UTF_8)).get("payload");
            versions.computeIfAbsent(payload.get("productId").asString(), k -> new ArrayList<>())
                    .add(payload.get("version").asLong());
            messageIds.add(response.getProps().getMessageId());
        }
        assertThat(messageIds).hasSize(total);
        List<Long> expected = new ArrayList<>();
        for (long v = 0; v < perAggregate; v++) {
            expected.add(v);
        }
        assertThat(versions).hasSize(aggregates);
        versions.values().forEach(list -> assertThat(list).containsExactlyElementsOf(expected));
        try (Connection connection = broker.connectAsAdministrator(); Channel channel = connection.createChannel()) {
            assertThat(channel.messageCount(EVENTS_QUEUE)).as("no duplicates left behind").isZero();
        }
    }

    @Test
    void theWriterRequiresTheBusinessTransactionAndBoundsTheMessageSize() {
        OutboxWriter writer = writer(properties("relay-a", Set.of()));
        assertThatThrownBy(() -> writer.append(CatalogEvents.PRODUCT_CREATED, "Product", "p", payload(UUID.randomUUID(), 1),
                UUID.randomUUID(), null)).isInstanceOf(IllegalStateException.class);

        String huge = "x".repeat(OutboxProperties.DEFAULT_MAX_MESSAGE_BYTES);
        ProductEventPayload big = new ProductEventPayload(UUID.randomUUID(), "SKU", huge, BigDecimal.ONE, "EUR",
                "ACTIVE", null, 1, Instant.EPOCH);
        assertThatThrownBy(() -> transactions.executeWithoutResult(status -> writer.append(
                CatalogEvents.PRODUCT_CREATED, "Product", "p", big, UUID.randomUUID(), null)))
                .isInstanceOf(OutboxWriter.MessageTooLargeException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_message", Integer.class)).isZero();
    }

    @Test
    void retentionPurgesOnlyPublishedRowsPastTheirRetention() {
        append(CatalogEvents.PRODUCT_CREATED, UUID.randomUUID(), 1);
        append(CatalogEvents.PRODUCT_CREATED, UUID.randomUUID(), 1);
        append(CatalogEvents.PRODUCT_CREATED, UUID.randomUUID(), 1);
        jdbc.update("""
                UPDATE outbox_message SET published_at = now() - interval '8 days'
                WHERE seq = (SELECT min(seq) FROM outbox_message)""");
        jdbc.update("""
                UPDATE outbox_message SET published_at = now() - interval '1 day'
                WHERE seq = (SELECT max(seq) FROM outbox_message)""");

        assertThat(store(properties("relay-a", Set.of())).purgePublished()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_message", Integer.class)).isEqualTo(2);
    }

    // ---- fixtures -------------------------------------------------------------------------

    private static int pending() {
        return jdbc.queryForObject("SELECT count(*) FROM outbox_message WHERE published_at IS NULL", Integer.class);
    }

    private static void drain(OutboxRelay relay) {
        for (int i = 0; i < 20 && pending() > 0; i++) {
            relay.relayOnce();
        }
        assertThat(pending()).isZero();
    }

    private static List<UUID> append(MessageContract<ProductEventPayload> contract, UUID product, long... versions) {
        OutboxWriter writer = writer(properties("writer", Set.of()));
        List<UUID> ids = new ArrayList<>();
        for (long version : versions) {
            ids.add(transactions.execute(status -> writer.append(contract, CatalogEvents.AGGREGATE_TYPE,
                    product.toString(), payload(product, version), product, null)));
        }
        return ids;
    }

    private static ProductEventPayload payload(UUID product, long version) {
        return new ProductEventPayload(product, "SKU-" + product, "Product", new BigDecimal("9.99"), "EUR", "ACTIVE",
                null, version, Instant.parse("2026-12-06T10:00:00Z"));
    }

    private static List<GetResponse> consume(String queue, int expected) throws IOException, java.util.concurrent.TimeoutException {
        List<GetResponse> responses = new ArrayList<>();
        try (Connection connection = broker.connect("inventory-service"); Channel channel = connection.createChannel()) {
            GetResponse response;
            while (responses.size() < expected && (response = channel.basicGet(queue, true)) != null) {
                responses.add(response);
            }
        }
        assertThat(responses).hasSize(expected);
        return responses;
    }

    private static OutboxProperties properties(String relayId, Set<String> optional) {
        return new OutboxProperties("catalog-service", false, relayId, 50, null, null, null, null, null, null, null,
                null, optional);
    }

    private static OutboxWriter writer(OutboxProperties properties) {
        return new OutboxWriter(jdbc, JSON, Clock.systemUTC(), properties);
    }

    private static OutboxStore store(OutboxProperties properties) {
        return new OutboxStore(jdbc, transactions, JSON, properties);
    }

    private static OutboxRelay relay(OutboxProperties properties) {
        return new OutboxRelay(store(properties),
                new OutboxPublisher(new RabbitTemplate(connectionFactory), properties.confirmTimeout()), properties,
                null);
    }

    private static HikariDataSource dataSource(String url, PostgreSQLContainer postgres, int pool) {
        HikariDataSource source = new HikariDataSource();
        source.setJdbcUrl(url);
        source.setUsername(postgres.getUsername());
        source.setPassword(postgres.getPassword());
        source.setMaximumPoolSize(pool);
        return source;
    }
}
