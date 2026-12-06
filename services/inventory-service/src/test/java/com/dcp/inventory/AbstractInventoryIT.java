package com.dcp.inventory;

import com.dcp.events.MessageEnvelope;
import com.dcp.events.inventory.InventoryMessages.CommitInventory;
import com.dcp.events.inventory.InventoryMessages.FenceOrder;
import com.dcp.events.inventory.InventoryMessages.Line;
import com.dcp.events.inventory.InventoryMessages.ReleaseInventory;
import com.dcp.events.inventory.InventoryMessages.ReserveInventory;
import com.dcp.events.inventory.InventoryMessages.RestockInventory;
import com.dcp.inventory.command.InventoryCommandService;
import com.dcp.inventory.command.LeaseSweeper;
import com.dcp.inventory.command.Reply;
import com.dcp.messaging.broker.RabbitMqBroker;
import com.dcp.test.JwksServer;
import com.dcp.test.SharedContainers;
import com.dcp.test.TestTokens;
import java.sql.Timestamp;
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
 * Boots the real Inventory service against PostgreSQL and the provisioned RabbitMQ broker: it
 * consumes {@code inventory.commands.q}/{@code inventory.events.q} and publishes replies as
 * {@code inventory-service}. The sweeper's schedule is off; tests run it explicitly and make leases
 * due relative to database time (§6.7.1). Every test uses its own orders and SKUs.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
public abstract class AbstractInventoryIT {

    protected static final TestTokens TOKENS = new TestTokens();

    @LocalServerPort
    protected int port;

    @Autowired
    protected JdbcTemplate jdbc;

    @Autowired
    protected TransactionTemplate transactions;

    @Autowired
    protected InventoryCommandService commands;

    @Autowired
    protected LeaseSweeper sweeper;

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
        registry.add("spring.rabbitmq.username", () -> "inventory-service");
        registry.add("spring.rabbitmq.password", () -> broker.passwordOf("inventory-service"));
        registry.add("dcp.security.issuer", () -> TestTokens.ISSUER);
        registry.add("dcp.security.jwk-set-uri", () -> JwksServer.shared(TOKENS).jwksUri());
        registry.add("dcp.outbox.poll-interval", () -> "100ms");
        registry.add("dcp.inventory.sweeper.enabled", () -> "false");
    }

    // ---- fixtures ---------------------------------------------------------------------------

    protected static String uniqueSku() {
        return "SKU-" + UUID.randomUUID().toString().substring(0, 18).toUpperCase();
    }

    protected String stock(int onHand) {
        String sku = uniqueSku();
        jdbc.update("INSERT INTO stock_item (sku, product_id, on_hand) VALUES (?, ?, ?)", sku, UUID.randomUUID(),
                onHand);
        return sku;
    }

    protected int onHand(String sku) {
        return jdbc.queryForObject("SELECT on_hand FROM stock_item WHERE sku = ?", Integer.class, sku);
    }

    protected int reserved(String sku) {
        return jdbc.queryForObject("SELECT reserved FROM stock_item WHERE sku = ?", Integer.class, sku);
    }

    protected Optional<String> reservationStatus(UUID orderId) {
        return jdbc.queryForList("SELECT status FROM reservation WHERE order_id = ?", String.class, orderId)
                .stream().findFirst();
    }

    /** A lease relative to the database clock. */
    protected Instant leaseInSeconds(long seconds) {
        return jdbc.queryForObject("SELECT now() + make_interval(secs => ?)", Timestamp.class, (double) seconds)
                .toInstant();
    }

    protected void leasePassed(UUID orderId) {
        jdbc.update("UPDATE reservation SET lease_expires_at = now() - interval '1 second' WHERE order_id = ?",
                orderId);
    }

    // ---- commands, called as the consumer calls them (inside one transaction) --------------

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
            return fenceFrom(generation - 1, UUID.randomUUID());
        }

        public Reply fenceFrom(long expectedPrevious, UUID controlOperationId) {
            return inTransaction(() -> commands.fence(envelope("FenceOrder", new FenceOrder(orderId, expectedPrevious,
                    generation, controlOperationId, sagaId, null, "FENCE_INVENTORY"))));
        }

        public Optional<Reply> reserve(Instant lease, Line... lines) {
            return reserve("reserve-" + orderId, lease, List.of(lines));
        }

        public Optional<Reply> reserve(String operationKey, Instant lease, List<Line> lines) {
            return inTransaction(() -> commands.reserve(envelope("ReserveInventory", new ReserveInventory(orderId,
                    sagaId, "RESERVE_INVENTORY", generation, operationKey, lines, lease))));
        }

        public Optional<Reply> commit() {
            return inTransaction(() -> commands.commit(envelope("CommitInventory", new CommitInventory(orderId,
                    sagaId, "COMMIT_INVENTORY", generation, "commit-" + orderId))));
        }

        public Optional<Reply> release() {
            return inTransaction(() -> commands.release(envelope("ReleaseInventory", new ReleaseInventory(orderId,
                    sagaId, "RELEASE_INVENTORY", generation, "release-" + orderId))));
        }

        public Optional<Reply> restock() {
            return inTransaction(() -> commands.restock(envelope("RestockInventory", new RestockInventory(orderId,
                    sagaId, "RESTOCK_INVENTORY", generation, "restock-" + orderId))));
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
