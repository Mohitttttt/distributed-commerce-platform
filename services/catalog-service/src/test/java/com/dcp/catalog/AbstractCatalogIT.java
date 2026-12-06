package com.dcp.catalog;

import com.dcp.messaging.broker.RabbitMqBroker;
import com.dcp.test.JwksServer;
import com.dcp.test.SharedContainers;
import com.dcp.test.TestTokens;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Boots the real Catalog service on a random port against PostgreSQL and the provisioned RabbitMQ
 * broker (committed topology and permissions; the service publishes as {@code catalog-service}).
 * Tokens are verified through the JWKS endpoint, as in production. Redis is configured by
 * subclasses. Tests use unique SKUs and categories, so they are independent of order.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
public abstract class AbstractCatalogIT {

    protected static final TestTokens TOKENS = new TestTokens();
    protected static final String ADMIN = TOKENS.admin("admin-1");
    protected static final String CUSTOMER = TOKENS.customer("customer-1");

    @LocalServerPort
    protected int port;

    @Autowired
    protected JdbcTemplate jdbc;

    protected Api api;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) throws Exception {
        PostgreSQLContainer postgres = SharedContainers.postgres();
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        RabbitMqBroker broker = RabbitMqBroker.shared();
        registry.add("spring.rabbitmq.host", broker::host);
        registry.add("spring.rabbitmq.port", broker::amqpPort);
        registry.add("spring.rabbitmq.username", () -> "catalog-service");
        registry.add("spring.rabbitmq.password", () -> broker.passwordOf("catalog-service"));
        registry.add("dcp.security.issuer", () -> TestTokens.ISSUER);
        registry.add("dcp.security.jwk-set-uri", () -> JwksServer.shared(TOKENS).jwksUri());
        registry.add("dcp.outbox.poll-interval", () -> "100ms");
    }

    @BeforeEach
    void client() {
        api = new Api("http://localhost:" + port);
    }

    protected static String uniqueSku() {
        return "SKU-" + UUID.randomUUID().toString().substring(0, 13).toUpperCase().replace('-', '0');
    }

    protected static String productJson(String sku, String name, String price, String status, String categoryId) {
        return """
                {"sku":"%s","name":"%s","description":"A test product","price":%s,"currency":"EUR",
                 "status":%s,"categoryId":%s}""".formatted(sku, name, price,
                status == null ? "null" : "\"" + status + "\"",
                categoryId == null ? "null" : "\"" + categoryId + "\"");
    }

    /** Creates a product as ADMIN and returns the response. */
    protected Api.Response createProduct(String name, String price, String status, String categoryId) {
        return api.post("/api/v1/products", ADMIN, productJson(uniqueSku(), name, price, status, categoryId))
                .assertStatus(201);
    }

    protected String createCategory() {
        return api.post("/api/v1/categories", ADMIN, "{\"name\":\"cat-" + UUID.randomUUID() + "\"}")
                .assertStatus(201).json().get("id").asString();
    }
}
