package com.dcp.notification;

import com.dcp.events.MessageEnvelope;
import com.dcp.messaging.broker.RabbitMqBroker;
import com.dcp.test.JwksServer;
import com.dcp.test.SharedContainers;
import com.dcp.test.TestTokens;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * Boots the real Notification service against PostgreSQL and the provisioned RabbitMQ broker: it
 * consumes {@code notification.events.q} as {@code notification-service} and delivers by SMTP to an
 * in-process catcher ({@link FakeSmtpServer}, standing in for Mailpit). Events are published under
 * the broker identity the committed permissions require for their routing key.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
public abstract class AbstractNotificationIT {

    protected static final TestTokens TOKENS = new TestTokens();
    protected static final FakeSmtpServer SMTP = FakeSmtpServer.shared();
    protected static final String OPERATOR = "ops@dcp.test";
    protected static final JsonMapper JSON = JsonMapper.builder().findAndAddModules().build();

    @LocalServerPort
    protected int port;

    @Autowired
    protected JdbcTemplate jdbc;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) throws Exception {
        PostgreSQLContainer postgres = SharedContainers.postgres();
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "12");
        RabbitMqBroker broker = RabbitMqBroker.shared();
        registry.add("spring.rabbitmq.host", broker::host);
        registry.add("spring.rabbitmq.port", broker::amqpPort);
        registry.add("spring.rabbitmq.username", () -> "notification-service");
        registry.add("spring.rabbitmq.password", () -> broker.passwordOf("notification-service"));
        registry.add("dcp.security.issuer", () -> TestTokens.ISSUER);
        registry.add("dcp.security.jwk-set-uri", () -> JwksServer.shared(TOKENS).jwksUri());
        registry.add("dcp.notification.delivery", () -> "smtp");
        registry.add("dcp.notification.smtp.host", () -> "127.0.0.1");
        registry.add("dcp.notification.smtp.port", SMTP::port);
        registry.add("dcp.notification.smtp.timeout", () -> "2s");
        registry.add("dcp.notification.operator-address", () -> OPERATOR);
    }

    protected Api api() {
        return new Api("http://localhost:" + port);
    }

    protected static <T> MessageEnvelope<T> envelope(String type, String producer, String aggregateType,
                                                     String aggregateId, T payload) {
        return new MessageEnvelope<>(UUID.randomUUID(), type, 1, Instant.now(), producer, UUID.randomUUID(), null,
                aggregateType, aggregateId, null, payload);
    }

    /** Publishes with publisher confirms as {@code user}; throws if the broker refuses it. */
    protected static void publish(String user, String routingKey, MessageEnvelope<?> envelope) throws Exception {
        try (Connection connection = RabbitMqBroker.shared().connect(user); Channel channel = connection.createChannel()) {
            channel.confirmSelect();
            AMQP.BasicProperties properties = new AMQP.BasicProperties.Builder()
                    .messageId(envelope.messageId().toString()).type(envelope.messageType())
                    .contentType("application/json").deliveryMode(2).build();
            channel.basicPublish("commerce.events", routingKey, true, properties, JSON.writeValueAsBytes(envelope));
            channel.waitForConfirmsOrDie(5_000);
        }
    }

    protected Map<String, Object> notificationFor(UUID sourceEventId) {
        return jdbc.queryForMap("SELECT * FROM notification WHERE source_event_id = ?", sourceEventId);
    }

    protected int notificationsFor(UUID sourceEventId) {
        return jdbc.queryForObject("SELECT count(*) FROM notification WHERE source_event_id = ?", Integer.class,
                sourceEventId);
    }

    protected static String uniqueEmail() {
        return "user-" + UUID.randomUUID().toString().substring(0, 8) + "@dcp.test";
    }
}
