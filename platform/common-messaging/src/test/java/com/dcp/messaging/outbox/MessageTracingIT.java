package com.dcp.messaging.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.dcp.events.Exchanges;
import com.dcp.events.MessageContract;
import com.dcp.events.catalog.CatalogEvents;
import com.dcp.events.catalog.ProductEventPayload;
import com.dcp.messaging.broker.RabbitMqBroker;
import com.dcp.messaging.inbox.InboxDispatcher;
import com.dcp.messaging.inbox.InboxHandlers;
import com.dcp.messaging.inbox.Settlement;
import com.dcp.messaging.tracing.MessageTracing;
import com.dcp.messaging.tracing.MicrometerMessageTracing;
import com.dcp.test.SharedContainers;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.GetResponse;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelPropagator;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * One trace across the outbox and the broker (PROJECT_SPEC.md §10, ADR-0010), with a real
 * OpenTelemetry SDK, PostgreSQL and the provisioned broker: a request span writes a message, the
 * relay publishes it under a producer span, the inbox consumes it under a consumer span, and a
 * message the handler writes carries the consumer span as its parent. Every hop shares one trace id.
 */
class MessageTracingIT {

    private static final String QUEUE = "inventory.events.q";
    private static final String SCHEMA = "tracing_it";
    private static final JsonMapper JSON = JsonMapper.builder().findAndAddModules().build();

    private static HikariDataSource dataSource;
    private static CachingConnectionFactory connectionFactory;
    private static JdbcTemplate jdbc;
    private static TransactionTemplate transactions;
    private static final InMemorySpanExporter SPANS = InMemorySpanExporter.create();
    private static OpenTelemetrySdk sdk;
    private static Tracer tracer;
    private static MessageTracing tracing;

    @BeforeAll
    static void infrastructure() throws Exception {
        PostgreSQLContainer postgres = SharedContainers.postgres();
        try (HikariDataSource admin = dataSource(postgres.getJdbcUrl(), postgres)) {
            new JdbcTemplate(admin).execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE; CREATE SCHEMA " + SCHEMA);
        }
        dataSource = dataSource(postgres.getJdbcUrl() + "&currentSchema=" + SCHEMA, postgres);
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute(Files.readString(Path.of("src/main/resources/db/outbox/outbox_message.sql")));
        jdbc.execute(Files.readString(Path.of("src/main/resources/db/inbox/processed_message.sql")));
        transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));

        RabbitMqBroker broker = RabbitMqBroker.shared();
        connectionFactory = new CachingConnectionFactory(broker.host(), broker.amqpPort());
        connectionFactory.setVirtualHost("dcp");
        connectionFactory.setUsername("catalog-service");
        connectionFactory.setPassword(broker.passwordOf("catalog-service"));
        connectionFactory.setPublisherConfirmType(CachingConnectionFactory.ConfirmType.CORRELATED);
        connectionFactory.setPublisherReturns(true);
        try (Connection connection = broker.connectAsAdministrator(); Channel channel = connection.createChannel()) {
            channel.queuePurge(QUEUE);
        }

        sdk = OpenTelemetrySdk.builder()
                .setTracerProvider(SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(SPANS)).build())
                .setPropagators(ContextPropagators.create(W3CTraceContextPropagator.getInstance()))
                .build();
        io.opentelemetry.api.trace.Tracer otel = sdk.getTracer("dcp-test");
        tracer = new OtelTracer(otel, new OtelCurrentTraceContext(), event -> { });
        tracing = new MicrometerMessageTracing(tracer, new OtelPropagator(sdk.getPropagators(), otel));
    }

    @AfterAll
    static void close() {
        sdk.close();
        connectionFactory.destroy();
        dataSource.close();
    }

    @Test
    void oneTraceSpansTheWriterTheRelayTheConsumerAndTheNextMessage() throws Exception {
        OutboxProperties properties = new OutboxProperties("catalog-service", false, "tracing-it", 50, null, null,
                null, null, null, null, null, null, null);
        OutboxWriter writer = new OutboxWriter(jdbc, JSON, Clock.systemUTC(), properties, tracing);
        UUID product = UUID.randomUUID();
        UUID correlationId = UUID.randomUUID();

        // 1. A request span writes the message in its business transaction.
        Span request = tracer.nextSpan().name("POST /api/v1/products").start();
        UUID first;
        try (Tracer.SpanInScope scope = tracer.withSpan(request)) {
            first = transactions.execute(status -> writer.append(CatalogEvents.PRODUCT_CREATED,
                    CatalogEvents.AGGREGATE_TYPE, product.toString(), payload(product, 1), correlationId, null));
        } finally {
            request.end();
        }
        String stored = header(first);
        assertThat(stored).startsWith("00-" + request.context().traceId() + "-" + request.context().spanId() + "-");
        assertThat(JSON.readTree(jdbc.queryForObject("SELECT payload::text FROM outbox_message WHERE id = ?",
                String.class, first)).get("traceparent").asString()).isEqualTo(stored);

        // 2. The relay publishes it, outside any span, under a producer span continuing the stored context.
        OutboxRelay relay = new OutboxRelay(new OutboxStore(jdbc, transactions, JSON, properties),
                new OutboxPublisher(new RabbitTemplate(connectionFactory), properties.confirmTimeout(), tracing),
                properties, null);
        assertThat(relay.relayOnce()).isEqualTo(1);

        // 3. The inbox consumes it; the handler logs under the message's correlation id and writes the
        //    next message in the same trace.
        Map<String, String> seen = new ConcurrentHashMap<>();
        InboxHandlers handlers = new InboxHandlers().on(CatalogEvents.PRODUCT_CREATED, envelope -> {
            seen.put("traceId", tracer.currentSpan().context().traceId());
            seen.put("spanId", tracer.currentSpan().context().spanId());
            seen.put("correlationId", String.valueOf(MDC.get("correlationId")));
            seen.put("next", writer.append(CatalogEvents.PRODUCT_UPDATED, CatalogEvents.AGGREGATE_TYPE,
                    product.toString(), payload(product, 2), envelope.correlationId(), envelope.messageId()).toString());
        });
        InboxDispatcher dispatcher = new InboxDispatcher(handlers, jdbc, transactions, JSON, "inventory-service",
                null, tracing);
        assertThat(dispatcher.process(delivered())).isEqualTo(Settlement.ACK);
        assertThat(MDC.get("correlationId")).as("the MDC is cleared after the message").isNull();

        SpanData requestSpan = span("POST /api/v1/products");
        SpanData producer = span("publish catalog.product-created");
        SpanData consumer = span("receive catalog.product-created");
        String traceId = request.context().traceId();
        assertThat(producer.getKind()).isEqualTo(SpanKind.PRODUCER);
        assertThat(producer.getTraceId()).isEqualTo(traceId);
        assertThat(producer.getParentSpanId()).isEqualTo(requestSpan.getSpanId());
        assertThat(producer.getAttributes().get(AttributeKey.stringKey("messaging.outcome"))).isEqualTo("routed");
        assertThat(producer.getStatus().getStatusCode()).isNotEqualTo(StatusCode.ERROR);
        assertThat(consumer.getKind()).isEqualTo(SpanKind.CONSUMER);
        assertThat(consumer.getTraceId()).isEqualTo(traceId);
        assertThat(consumer.getParentSpanId()).isEqualTo(producer.getSpanId());
        assertThat(consumer.getAttributes().asMap().toString()).contains("messaging.outcome=ack",
                "messaging.consumer.group.name=inventory-service");

        assertThat(seen).containsEntry("traceId", traceId).containsEntry("spanId", consumer.getSpanId())
                .containsEntry("correlationId", correlationId.toString());
        assertThat(header(UUID.fromString(seen.get("next"))))
                .as("the handler's message continues the trace from the consumer span")
                .startsWith("00-" + traceId + "-" + consumer.getSpanId() + "-");
    }

    @Test
    void aPublishTheBrokerRefusesEndsItsProducerSpanWithTheError() {
        // catalog-service may not write inventory.fence (§7.1): the broker closes the channel, and the
        // confirm stage (not the send) reports the failure. The span must still be open to record it.
        MessageContract<ProductEventPayload> forbidden = new MessageContract<>("FenceOrder", 1, Exchanges.COMMANDS,
                "inventory.fence", ProductEventPayload.class);
        OutboxProperties properties = new OutboxProperties("catalog-service", false, "tracing-refused", 50, null,
                null, null, null, null, null, null, null, null);
        OutboxWriter writer = new OutboxWriter(jdbc, JSON, Clock.systemUTC(), properties, tracing);
        UUID product = UUID.randomUUID();
        UUID id = transactions.execute(status -> writer.append(forbidden, CatalogEvents.AGGREGATE_TYPE,
                product.toString(), payload(product, 1), UUID.randomUUID(), null));
        OutboxRelay relay = new OutboxRelay(new OutboxStore(jdbc, transactions, JSON, properties),
                new OutboxPublisher(new RabbitTemplate(connectionFactory), properties.confirmTimeout(), tracing),
                properties, null);
        try {
            relay.relayOnce();

            SpanData producer = span("publish inventory.fence");
            assertThat(producer.getKind()).isEqualTo(SpanKind.PRODUCER);
            assertThat(producer.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
            assertThat(producer.getAttributes().get(AttributeKey.stringKey("messaging.outcome")))
                    .isIn("failed", "ambiguous");
            assertThat(producer.getEvents()).as("the failure is recorded as an exception event")
                    .anySatisfy(event -> assertThat(event.getName()).isEqualTo("exception"));
            assertThat(jdbc.queryForObject("SELECT published_at IS NULL FROM outbox_message WHERE id = ?",
                    Boolean.class, id)).isTrue();
        } finally {
            jdbc.update("DELETE FROM outbox_message WHERE id = ?", id);
        }
    }

    @Test
    void withoutATracerNothingIsRecordedOrPropagated() {
        OutboxProperties properties = new OutboxProperties("catalog-service", false, "tracing-none", 50, null, null,
                null, null, null, null, null, null, null);
        OutboxWriter writer = new OutboxWriter(jdbc, JSON, Clock.systemUTC(), properties);
        UUID product = UUID.randomUUID();
        UUID id = transactions.execute(status -> writer.append(CatalogEvents.PRODUCT_CREATED,
                CatalogEvents.AGGREGATE_TYPE, product.toString(), payload(product, 1), UUID.randomUUID(), null));
        assertThat(header(id)).isNull();
        jdbc.update("DELETE FROM outbox_message WHERE id = ?", id);
    }

    private static String header(UUID id) {
        return jdbc.queryForObject("SELECT headers ->> 'traceparent' FROM outbox_message WHERE id = ?", String.class,
                id);
    }

    private static SpanData span(String name) {
        return SPANS.getFinishedSpanItems().stream().filter(s -> s.getName().equals(name)).findFirst()
                .orElseThrow(() -> new AssertionError("no span " + name + " in " + SPANS.getFinishedSpanItems()));
    }

    private static Message delivered() throws Exception {
        try (Connection connection = RabbitMqBroker.shared().connectAsAdministrator();
             Channel channel = connection.createChannel()) {
            GetResponse response = null;
            for (int i = 0; i < 50 && response == null; i++) {
                response = channel.basicGet(QUEUE, true);
                if (response == null) {
                    Thread.sleep(100);
                }
            }
            assertThat(response).as("the message reached " + QUEUE).isNotNull();
            MessageProperties properties = new MessageProperties();
            properties.setReceivedExchange(response.getEnvelope().getExchange());
            properties.setReceivedRoutingKey(response.getEnvelope().getRoutingKey());
            response.getProps().getHeaders().forEach((k, v) -> properties.setHeader(k, String.valueOf(v)));
            return new Message(response.getBody(), properties);
        }
    }

    private static ProductEventPayload payload(UUID product, long version) {
        return new ProductEventPayload(product, "SKU-" + product, "Product", new BigDecimal("9.99"), "EUR", "ACTIVE",
                null, version, Instant.parse("2026-12-06T10:00:00Z"));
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
