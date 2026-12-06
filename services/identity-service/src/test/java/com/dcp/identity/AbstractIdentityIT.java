package com.dcp.identity;

import com.dcp.messaging.broker.RabbitMqBroker;
import com.dcp.test.SharedContainers;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Boots the real Identity service on a random port against a PostgreSQL container on the Compose
 * image (one per test JVM). Redis is configured by subclasses: {@link IdentityIntegrationTest} uses
 * the shared Valkey container, the Redis-outage test an unreachable address. Subclasses use unique emails and client IPs, so
 * tests are independent of execution order without truncating tables.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
public abstract class AbstractIdentityIT {

    public static final String ISSUER = "http://identity-service:8081";
    public static final String KEY_ID = "test-key-1";
    public static final String ORDER_CLIENT_SECRET = "order-service-test-secret-0123456789";
    public static final String ADMIN_EMAIL = "admin@dcp.test";
    public static final String ADMIN_PASSWORD = "Root-Operator-Key-4242";

    static final Path SIGNING_KEY = writeSigningKey();
    private static final AtomicInteger IP_SEQUENCE = new AtomicInteger(1);

    @LocalServerPort
    protected int port;

    @Autowired
    protected JdbcTemplate jdbc;

    protected Http http;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) throws Exception {
        PostgreSQLContainer postgres = SharedContainers.postgres();
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("dcp.security.issuer", () -> ISSUER);
        registry.add("dcp.identity.issuer", () -> ISSUER);
        registry.add("dcp.identity.signing.private-key-path", SIGNING_KEY::toString);
        registry.add("dcp.identity.signing.key-id", () -> KEY_ID);
        registry.add("dcp.identity.bcrypt-strength", () -> "10");
        registry.add("dcp.identity.bootstrap-admin.email", () -> ADMIN_EMAIL);
        registry.add("dcp.identity.bootstrap-admin.password", () -> ADMIN_PASSWORD);
        registry.add("ORDER_SERVICE_CLIENT_SECRET", () -> ORDER_CLIENT_SECRET);
        // The provisioned broker: UserRegistered is relayed under identity-service's own identity.
        RabbitMqBroker broker = RabbitMqBroker.shared();
        registry.add("spring.rabbitmq.host", broker::host);
        registry.add("spring.rabbitmq.port", broker::amqpPort);
        registry.add("spring.rabbitmq.username", () -> "identity-service");
        registry.add("spring.rabbitmq.password", () -> broker.passwordOf("identity-service"));
        registry.add("dcp.outbox.poll-interval", () -> "100ms");
    }

    @BeforeEach
    void httpClient() {
        http = new Http("http://localhost:" + port, nextClientIp());
    }

    /** A client address no other test uses, so IP throttling never couples tests. */
    protected static String nextClientIp() {
        int n = IP_SEQUENCE.getAndIncrement();
        return "10." + (n >> 16 & 255) + "." + (n >> 8 & 255) + "." + (n & 255);
    }

    protected static String uniqueEmail() {
        return "user-" + UUID.randomUUID() + "@dcp.test";
    }

    protected static final String GOOD_PASSWORD = "Correct-Horse-Staple-91";

    /** Registers a customer and returns the login response. */
    protected Http.Response registerAndLogin(String email) {
        http.post("/api/v1/auth/register", Http.json("email", email, "password", GOOD_PASSWORD))
                .assertStatus(202);
        return http.post("/api/v1/auth/login", Http.json("email", email, "password", GOOD_PASSWORD))
                .assertStatus(200);
    }

    private static Path writeSigningKey() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            KeyPair pair = generator.generateKeyPair();
            Path file = Files.createTempFile("dcp-identity-test-key", ".pem");
            file.toFile().deleteOnExit();
            Files.writeString(file, pem("PRIVATE KEY", pair.getPrivate().getEncoded()), StandardCharsets.US_ASCII);
            return file;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String pem(String type, byte[] der) {
        String body = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(der);
        return "-----BEGIN " + type + "-----\n" + body + "\n-----END " + type + "-----\n";
    }
}
