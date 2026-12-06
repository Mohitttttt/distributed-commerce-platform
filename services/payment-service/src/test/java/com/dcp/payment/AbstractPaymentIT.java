package com.dcp.payment;

import com.dcp.events.MessageEnvelope;
import com.dcp.events.payment.PaymentMessages.AuthorizePayment;
import com.dcp.events.payment.PaymentMessages.CapturePayment;
import com.dcp.events.payment.PaymentMessages.FenceOrder;
import com.dcp.events.payment.PaymentMessages.RefundPayment;
import com.dcp.events.payment.PaymentMessages.VoidPayment;
import com.dcp.messaging.broker.RabbitMqBroker;
import com.dcp.payment.command.PaymentCommandService;
import com.dcp.payment.command.PaymentScheduler;
import com.dcp.payment.command.Reply;
import com.dcp.test.JwksServer;
import com.dcp.test.SharedContainers;
import com.dcp.test.TestTokens;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Boots the real Payment service against PostgreSQL and the provisioned RabbitMQ broker: it
 * consumes {@code payment.commands.q} and publishes replies as {@code payment-service}. The
 * scheduler's thread is off and refunds complete immediately when it runs: tests run it explicitly.
 * Every test uses its own orders.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
public abstract class AbstractPaymentIT {

    protected static final TestTokens TOKENS = new TestTokens();
    protected static final BigDecimal AMOUNT = new BigDecimal("25.00");

    @LocalServerPort
    protected int port;

    @Autowired
    protected JdbcTemplate jdbc;

    @Autowired
    protected TransactionTemplate transactions;

    @Autowired
    protected PaymentCommandService commands;

    @Autowired
    protected PaymentScheduler scheduler;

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
        registry.add("spring.rabbitmq.username", () -> "payment-service");
        registry.add("spring.rabbitmq.password", () -> broker.passwordOf("payment-service"));
        registry.add("dcp.security.issuer", () -> TestTokens.ISSUER);
        registry.add("dcp.security.jwk-set-uri", () -> JwksServer.shared(TOKENS).jwksUri());
        registry.add("dcp.outbox.poll-interval", () -> "100ms");
        registry.add("dcp.payment.scheduler.enabled", () -> "false");
        registry.add("dcp.payment.simulation.refund-delay", () -> "0ms");
    }

    // ---- fixtures ---------------------------------------------------------------------------

    protected Optional<String> paymentStatus(UUID orderId) {
        return jdbc.queryForList("SELECT status FROM payment WHERE order_id = ?", String.class, orderId).stream()
                .findFirst();
    }

    protected int receipts(UUID orderId) {
        return jdbc.queryForObject("SELECT count(*) FROM participant_operation_receipt WHERE order_id = ?",
                Integer.class, orderId);
    }

    /** Reply types written to the outbox for an order, oldest first. */
    protected List<String> replies(UUID orderId) {
        return jdbc.queryForList("SELECT message_type FROM outbox_message WHERE aggregate_id = ? ORDER BY seq",
                String.class, orderId.toString());
    }

    protected void authorizationWindowPassed(UUID orderId) {
        jdbc.update("UPDATE payment SET authorization_expires_at = now() - interval '1 second' WHERE order_id = ?",
                orderId);
    }

    protected <T> T inTransaction(Supplier<T> work) {
        return transactions.execute(status -> work.get());
    }

    /** One saga's view of an order: generation, saga id and stable operation keys. */
    protected final class Saga {
        public final UUID orderId;
        public final UUID sagaId = UUID.randomUUID();
        public final long generation;

        public Saga(UUID orderId, long generation) {
            this.orderId = orderId;
            this.generation = generation;
        }

        public Reply fence() {
            return fenceFrom(generation - 1, sagaId);
        }

        public Reply fenceFrom(long expectedPrevious, UUID controlOperationId) {
            return inTransaction(() -> commands.fence(envelope("FenceOrder", new FenceOrder(orderId, expectedPrevious,
                    generation, controlOperationId, sagaId, null, "FENCE_PAYMENT"))));
        }

        public Optional<Reply> authorize(BigDecimal amount) {
            return inTransaction(() -> commands.authorize(envelope("AuthorizePayment", new AuthorizePayment(orderId,
                    sagaId, "AUTHORIZE_PAYMENT", generation, sagaId + ":AUTHORIZE_PAYMENT", UUID.randomUUID(), amount,
                    "USD"))));
        }

        public Optional<Reply> capture() {
            return inTransaction(() -> commands.capture(envelope("CapturePayment", new CapturePayment(orderId, sagaId,
                    "CAPTURE_PAYMENT", generation, sagaId + ":CAPTURE_PAYMENT"))));
        }

        public Optional<Reply> voidPayment() {
            return inTransaction(() -> commands.voidPayment(envelope("VoidPayment", new VoidPayment(orderId, sagaId,
                    "VOID_PAYMENT", generation, sagaId + ":VOID_PAYMENT"))));
        }

        public Optional<Reply> refund(UUID attemptId, BigDecimal amount) {
            return inTransaction(() -> commands.refund(envelope("RefundPayment", new RefundPayment(orderId, sagaId,
                    "REFUND_PAYMENT", generation, attemptId.toString(), amount, "USD", attemptId))));
        }
    }

    protected Saga placement() {
        Saga saga = new Saga(UUID.randomUUID(), 1);
        saga.fence();
        return saga;
    }

    protected static <T> MessageEnvelope<T> envelope(String type, T payload) {
        return new MessageEnvelope<>(UUID.randomUUID(), type, 1, Instant.now(), "order-service", UUID.randomUUID(),
                null, "Order", UUID.randomUUID().toString(), null, payload);
    }
}
