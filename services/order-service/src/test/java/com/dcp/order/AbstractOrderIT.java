package com.dcp.order;

import com.dcp.events.MessageEnvelope;
import com.dcp.events.inventory.InventoryMessages;
import com.dcp.events.payment.PaymentMessages;
import com.dcp.messaging.broker.RabbitMqBroker;
import com.dcp.order.order.OrderService;
import com.dcp.order.order.OrderService.CreateOrderRequest;
import com.dcp.order.order.OrderService.LineRequest;
import com.dcp.order.saga.SagaEngine;
import com.dcp.order.saga.SagaScheduler;
import com.dcp.test.JwksServer;
import com.dcp.test.SharedContainers;
import com.dcp.test.TestTokens;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Boots the real Order service against PostgreSQL and the provisioned broker (as order-service),
 * with Identity's token endpoint and Catalog's batch endpoint stubbed. The scheduler's thread is
 * off: tests make deadlines due relative to database time (§6.7.1) and run it explicitly.
 * Participants are played by {@link Participants}, which answers the commands the saga wrote to the
 * outbox exactly as Inventory and Payment would, through the consumer's entry points.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
public abstract class AbstractOrderIT {

    protected static final TestTokens TOKENS = new TestTokens();

    @LocalServerPort
    protected int port;

    @Autowired
    protected JdbcTemplate jdbc;

    @Autowired
    protected TransactionTemplate transactions;

    @Autowired
    protected SagaEngine engine;

    @Autowired
    protected SagaScheduler scheduler;

    @Autowired
    protected OrderService orders;

    @Autowired
    protected JsonMapper json;

    protected static CatalogStub catalog;

    /** Participant status queries for reconciliation (§6.8.2 step 3). */
    protected static ParticipantStub participants;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) throws Exception {
        PostgreSQLContainer postgres = SharedContainers.postgres();
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "24");
        RabbitMqBroker broker = RabbitMqBroker.shared();
        registry.add("spring.rabbitmq.host", broker::host);
        registry.add("spring.rabbitmq.port", broker::amqpPort);
        registry.add("spring.rabbitmq.username", () -> "order-service");
        registry.add("spring.rabbitmq.password", () -> broker.passwordOf("order-service"));
        registry.add("dcp.security.issuer", () -> TestTokens.ISSUER);
        registry.add("dcp.security.jwk-set-uri", () -> JwksServer.shared(TOKENS).jwksUri());
        registry.add("dcp.outbox.poll-interval", () -> "100ms");
        catalog = CatalogStub.shared();
        registry.add("dcp.order.catalog.base-url", catalog::baseUrl);
        registry.add("dcp.order.catalog.timeout", () -> "1s");
        registry.add("dcp.order.service-client.token-uri", () -> catalog.baseUrl() + "/oauth2/token");
        registry.add("dcp.order.service-client.client-secret", () -> "test-only-secret");
        registry.add("dcp.order.scheduler.enabled", () -> "false");
        participants = ParticipantStub.shared();
        registry.add("dcp.order.reconciliation.inventory-url", participants::baseUrl);
        registry.add("dcp.order.reconciliation.payment-url", participants::baseUrl);
        registry.add("dcp.order.reconciliation.job.enabled", () -> "false");
        registry.add("dcp.order.reconciliation.sweep.enabled", () -> "false");
        registry.add("dcp.reconciliation.status-query-timeout", () -> "2s");
    }

    // ---- fixtures ---------------------------------------------------------------------------

    protected static String uniqueSku() {
        return "SKU-" + UUID.randomUUID().toString().substring(0, 18).toUpperCase();
    }

    /** Places an order through the service (a real Catalog round trip to the stub). */
    protected UUID place(UUID customer, int... quantities) {
        List<LineRequest> lines = new ArrayList<>();
        for (int quantity : quantities) {
            lines.add(new LineRequest(catalog.add(uniqueSku(), "10.00").id(), quantity));
        }
        return orders.create(customer, UUID.randomUUID().toString(), new CreateOrderRequest(lines)).orderId();
    }

    protected UUID place() {
        return place(UUID.randomUUID(), 2);
    }

    protected String orderStatus(UUID orderId) {
        return jdbc.queryForObject("SELECT status FROM orders WHERE id = ?", String.class, orderId);
    }

    protected long generation(UUID orderId) {
        return jdbc.queryForObject("SELECT saga_generation FROM orders WHERE id = ?", Long.class, orderId);
    }

    /** "TYPE:STATUS:generation[:trigger]" per saga, oldest first. */
    protected List<String> sagas(UUID orderId) {
        return jdbc.query("SELECT saga_type, status, saga_generation, trigger FROM saga_instance WHERE order_id = ? "
                + "ORDER BY saga_generation", (rs, n) -> rs.getString(1) + ":" + rs.getString(2) + ":"
                + rs.getLong(3) + (rs.getString(4).equals("ORDER_PLACED") ? "" : ":" + rs.getString(4)), orderId);
    }

    protected String stepStatus(UUID orderId, String step) {
        List<String> found = jdbc.queryForList("SELECT st.status FROM saga_step st JOIN saga_instance s "
                + "ON s.id = st.saga_id WHERE s.order_id = ? AND st.step = ? ORDER BY s.saga_generation DESC",
                String.class, orderId, step);
        return found.isEmpty() ? null : found.getFirst();
    }

    protected List<String> cases(UUID orderId) {
        return jdbc.queryForList("SELECT reason || ':' || status FROM reconciliation_case WHERE order_id = ? "
                + "ORDER BY opened_at", String.class, orderId);
    }

    protected List<String> events(UUID orderId) {
        return jdbc.queryForList("SELECT message_type FROM outbox_message WHERE aggregate_type = 'Order' "
                + "AND aggregate_id = ? AND exchange = 'commerce.events' ORDER BY seq", String.class,
                orderId.toString());
    }

    /** Commands written for the order, oldest first, as "Type@generation". */
    protected List<String> commands(UUID orderId) {
        return jdbc.query("SELECT message_type, payload FROM outbox_message WHERE aggregate_type = 'Order' "
                + "AND aggregate_id = ? AND exchange = 'commerce.commands' ORDER BY seq", (rs, n) -> {
                    JsonNode p = json.readTree(rs.getString(2)).path("payload");
                    long g = p.has("sagaGeneration") ? p.path("sagaGeneration").asLong() : p.path("newGeneration").asLong();
                    return rs.getString(1) + "@" + g;
                }, orderId.toString());
    }

    protected int observations(UUID orderId, String disposition) {
        return jdbc.queryForObject("SELECT count(*) FROM participant_observation WHERE order_id = ? AND disposition = ?",
                Integer.class, orderId, disposition);
    }

    protected void stepDue(UUID orderId, String step) {
        jdbc.update("UPDATE saga_step st SET step_deadline_at = now() - interval '1 second' FROM saga_instance s "
                + "WHERE s.id = st.saga_id AND s.order_id = ? AND st.step = ? AND st.status = 'IN_FLIGHT'",
                orderId, step);
    }

    protected void inTransaction(Runnable work) {
        transactions.executeWithoutResult(status -> work.run());
    }

    // ---- participants -----------------------------------------------------------------------

    /**
     * Answers the newest command of a type for one order, echoing its saga identity, as a
     * participant does; the reply is applied through the same handler the consumer calls.
     */
    protected final class Participants {

        public final UUID orderId;

        public Participants(UUID orderId) {
            this.orderId = orderId;
        }

        public JsonNode command(String type) {
            List<String> payloads = jdbc.queryForList("SELECT payload FROM outbox_message WHERE aggregate_type = 'Order' "
                    + "AND aggregate_id = ? AND message_type = ? ORDER BY seq DESC LIMIT 1", String.class,
                    orderId.toString(), type);
            if (payloads.isEmpty()) {
                throw new AssertionError("No " + type + " command for order " + orderId + "; commands: "
                        + commands(orderId));
            }
            return json.readTree(payloads.getFirst()).path("payload");
        }

        private UUID sagaId(JsonNode c) {
            return UUID.fromString(c.path("sagaId").asString());
        }

        /** Both participants accept the newest fences, reporting the given snapshot states. */
        public Participants fenced(String reservationStatus, String paymentStatus) {
            inventoryFenced(reservationStatus);
            paymentFenced(paymentStatus);
            return this;
        }

        public Participants fenced() {
            return fenced(null, null);
        }

        public void inventoryFenced(String reservationStatus) {
            JsonNode c = newestFence("FENCE_INVENTORY");
            long generation = c.path("newGeneration").asLong();
            var reservation = reservationStatus == null ? null : new InventoryMessages.ReservationState(
                    UUID.randomUUID(), reservationStatus, 1, generation, Instant.now(), List.of());
            apply(engine::inventoryFenced, "OrderFenced", new InventoryMessages.OrderFenced("inventory-service", orderId,
                    UUID.fromString(c.path("controlOperationId").asString()), sagaId(c), null, c.path("step").asString(),
                    generation, new InventoryMessages.InventorySnapshot(orderId, generation, null, reservation, List.of())));
        }

        public void paymentFenced(String paymentStatus) {
            JsonNode c = newestFence("FENCE_PAYMENT");
            long generation = c.path("newGeneration").asLong();
            var payment = paymentStatus == null ? null : new PaymentMessages.PaymentState(UUID.randomUUID(),
                    paymentStatus, 1, generation, BigDecimal.TEN, "USD", Instant.now());
            apply(engine::paymentFenced, "OrderFenced", new PaymentMessages.OrderFenced("payment-service", orderId,
                    UUID.fromString(c.path("controlOperationId").asString()), sagaId(c), null, c.path("step").asString(),
                    generation, new PaymentMessages.PaymentSnapshot(orderId, generation, null, payment, List.of())));
        }

        public void inventoryFencedAt(long acceptedGeneration) {
            JsonNode c = newestFence("FENCE_INVENTORY");
            apply(engine::inventoryFenced, "OrderFenced", new InventoryMessages.OrderFenced("inventory-service", orderId,
                    UUID.fromString(c.path("controlOperationId").asString()), sagaId(c), null, c.path("step").asString(),
                    acceptedGeneration, new InventoryMessages.InventorySnapshot(orderId, acceptedGeneration, null, null,
                            List.of())));
        }

        public void paymentFenceRejected() {
            JsonNode c = newestFence("FENCE_PAYMENT");
            apply(engine::paymentFenceRejected, "OrderFenceRejected", new PaymentMessages.OrderFenceRejected(
                    "payment-service", orderId, UUID.fromString(c.path("controlOperationId").asString()), sagaId(c),
                    null, c.path("step").asString(), "GENERATION_MISMATCH", 7));
        }

        private JsonNode newestFence(String step) {
            List<String> payloads = jdbc.queryForList("SELECT payload FROM outbox_message WHERE aggregate_id = ? "
                    + "AND message_type = 'FenceOrder' AND payload -> 'payload' ->> 'step' = ? ORDER BY seq DESC LIMIT 1",
                    String.class, orderId.toString(), step);
            if (payloads.isEmpty()) {
                throw new AssertionError("No " + step + " fence for " + orderId);
            }
            return json.readTree(payloads.getFirst()).path("payload");
        }

        public Participants reserved() {
            JsonNode c = command("ReserveInventory");
            apply(engine::inventoryReserved, "InventoryReserved", new InventoryMessages.InventoryReserved(orderId,
                    sagaId(c), c.path("step").asString(), c.path("sagaGeneration").asLong(),
                    c.path("operationKey").asString(), UUID.randomUUID(), Instant.now(), List.of()));
            return this;
        }

        public void reservationFailed() {
            JsonNode c = command("ReserveInventory");
            apply(engine::inventoryReservationFailed, "InventoryReservationFailed",
                    new InventoryMessages.InventoryReservationFailed(orderId, sagaId(c), c.path("step").asString(),
                            c.path("sagaGeneration").asLong(), c.path("operationKey").asString(), "INSUFFICIENT_STOCK",
                            List.of()));
        }

        public Participants authorized() {
            JsonNode c = command("AuthorizePayment");
            apply(engine::paymentAuthorized, "PaymentAuthorized", new PaymentMessages.PaymentAuthorized(orderId,
                    sagaId(c), c.path("step").asString(), c.path("sagaGeneration").asLong(),
                    c.path("operationKey").asString(), UUID.randomUUID(), Instant.now().plusSeconds(3600)));
            return this;
        }

        public void declined() {
            JsonNode c = command("AuthorizePayment");
            apply(engine::paymentDeclined, "PaymentDeclined", new PaymentMessages.PaymentDeclined(orderId, sagaId(c),
                    c.path("step").asString(), c.path("sagaGeneration").asLong(), c.path("operationKey").asString(),
                    "INSUFFICIENT_FUNDS"));
        }

        public Participants committed() {
            JsonNode c = command("CommitInventory");
            apply(engine::inventoryCommitted, "InventoryCommitted", new InventoryMessages.InventoryCommitted(orderId,
                    sagaId(c), c.path("step").asString(), c.path("sagaGeneration").asLong(),
                    c.path("operationKey").asString(), UUID.randomUUID()));
            return this;
        }

        public void commitFailed(String reason) {
            JsonNode c = command("CommitInventory");
            apply(engine::inventoryCommitFailed, "InventoryCommitFailed", new InventoryMessages.InventoryCommitFailed(
                    orderId, sagaId(c), c.path("step").asString(), c.path("sagaGeneration").asLong(),
                    c.path("operationKey").asString(), reason));
        }

        public void captured() {
            JsonNode c = command("CapturePayment");
            apply(engine::paymentCaptured, "PaymentCaptured", new PaymentMessages.PaymentCaptured(orderId, sagaId(c),
                    c.path("step").asString(), c.path("sagaGeneration").asLong(), c.path("operationKey").asString(),
                    UUID.randomUUID()));
        }

        public void captureFailed() {
            JsonNode c = command("CapturePayment");
            apply(engine::paymentCaptureFailed, "PaymentCaptureFailed", new PaymentMessages.PaymentCaptureFailed(orderId,
                    sagaId(c), c.path("step").asString(), c.path("sagaGeneration").asLong(),
                    c.path("operationKey").asString(), "CAPTURE_DECLINED"));
        }

        public void released() {
            JsonNode c = command("ReleaseInventory");
            apply(engine::inventoryReleased, "InventoryReleased", new InventoryMessages.InventoryReleased(orderId,
                    sagaId(c), c.path("step").asString(), c.path("sagaGeneration").asLong(),
                    c.path("operationKey").asString(), "RELEASED"));
        }

        public void restocked() {
            JsonNode c = command("RestockInventory");
            apply(engine::inventoryRestocked, "InventoryRestocked", new InventoryMessages.InventoryRestocked(orderId,
                    sagaId(c), c.path("step").asString(), c.path("sagaGeneration").asLong(),
                    c.path("operationKey").asString(), UUID.randomUUID()));
        }

        public void voided() {
            JsonNode c = command("VoidPayment");
            apply(engine::paymentVoided, "PaymentVoided", new PaymentMessages.PaymentVoided(orderId, sagaId(c),
                    c.path("step").asString(), c.path("sagaGeneration").asLong(), c.path("operationKey").asString(),
                    "VOIDED"));
        }

        public void voidRejected() {
            JsonNode c = command("VoidPayment");
            apply(engine::paymentVoidRejected, "PaymentVoidRejected", new PaymentMessages.PaymentVoidRejected(orderId,
                    sagaId(c), c.path("step").asString(), c.path("sagaGeneration").asLong(),
                    c.path("operationKey").asString(), "ALREADY_CAPTURED"));
        }

        public void refunded() {
            JsonNode c = command("RefundPayment");
            apply(engine::paymentRefunded, "PaymentRefunded", new PaymentMessages.PaymentRefunded(orderId, sagaId(c),
                    c.path("step").asString(), c.path("sagaGeneration").asLong(), c.path("operationKey").asString(),
                    UUID.fromString(c.path("refundAttemptId").asString())));
        }

        public void refundFailed() {
            JsonNode c = command("RefundPayment");
            apply(engine::paymentRefundFailed, "PaymentRefundFailed", new PaymentMessages.PaymentRefundFailed(orderId,
                    sagaId(c), c.path("step").asString(), c.path("sagaGeneration").asLong(),
                    c.path("operationKey").asString(), UUID.fromString(c.path("refundAttemptId").asString()),
                    "REFUND_DECLINED"));
        }

        /** Delivers a reply exactly as the consumer would: one transaction, the handler. */
        public <T> void apply(Consumer<MessageEnvelope<T>> handler, String type, T payload) {
            inTransaction(() -> handler.accept(envelope(type, payload)));
        }

        public <T> MessageEnvelope<T> envelope(String type, T payload) {
            return new MessageEnvelope<>(UUID.randomUUID(), type, 1, Instant.now(), "participant", orderId, null,
                    "InventoryOrder", orderId.toString(), null, payload);
        }
    }

    protected static <T> List<T> listOf(T[] items) {
        return Arrays.asList(items);
    }

    protected static Map<String, Object> row(Object... keyValues) {
        java.util.LinkedHashMap<String, Object> map = new java.util.LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            map.put((String) keyValues[i], keyValues[i + 1]);
        }
        return map;
    }
}
