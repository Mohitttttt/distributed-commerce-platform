package com.dcp.messaging.inbox;

import com.dcp.events.MessageEnvelope;
import com.dcp.messaging.inbox.InboxHandlers.Registration;
import com.rabbitmq.client.Channel;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.listener.api.ChannelAwareMessageListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Consumes deliveries in manual-acknowledgement mode (PROJECT_SPEC.md §7.4, §8.2):
 *
 * <ol>
 *   <li>parse the envelope; unknown types, unsupported schema versions, a routing key that does not
 *       match the type's contract, and malformed bodies are permanent failures;</li>
 *   <li>in one transaction, insert {@code (consumer, messageId)} into {@code processed_message} and
 *       run the handler; a duplicate insert means the message was processed before, so it is
 *       acknowledged and skipped;</li>
 *   <li>settle only after the transaction outcome is known: ack on commit,
 *       {@code basic.reject(requeue=true)} on a transient failure, {@code basic.reject(requeue=false)}
 *       on a permanent one. {@code basic.nack} is never used.</li>
 * </ol>
 *
 * Unknown properties are ignored when reading a message: changes within a schema version are
 * additive (§7.2).
 */
public class InboxDispatcher implements ChannelAwareMessageListener {

    private static final Logger log = LoggerFactory.getLogger(InboxDispatcher.class);
    private static final String DEDUP = """
            INSERT INTO processed_message (consumer, message_id, message_type) VALUES (?, ?, ?)
            ON CONFLICT DO NOTHING
            """;

    private final InboxHandlers handlers;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final JsonMapper json;
    private final String consumer;
    private final MeterRegistry meters;

    public InboxDispatcher(InboxHandlers handlers, JdbcTemplate jdbc, TransactionTemplate transactions,
                           JsonMapper json, String consumer, MeterRegistry meters) {
        this.handlers = handlers;
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.json = json.rebuild().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
        this.consumer = consumer;
        this.meters = meters;
    }

    @Override
    public void onMessage(Message message, Channel channel) throws IOException {
        long tag = message.getMessageProperties().getDeliveryTag();
        switch (process(message)) {
            case ACK -> channel.basicAck(tag, false);
            case RETRY -> channel.basicReject(tag, true);
            case REJECT -> channel.basicReject(tag, false);
        }
    }

    /** Processes one delivery and returns how it must be settled. Never throws. */
    public Settlement process(Message message) {
        MessageProperties properties = message.getMessageProperties();
        String type = "unknown";
        try {
            JsonNode root = json.readTree(message.getBody());
            JsonNode typeNode = root.get("messageType");
            type = typeNode == null || !typeNode.isString() ? "unknown" : typeNode.asString();
            Registration<?> registration = handlers.find(type).orElse(null);
            if (registration == null) {
                return reject(type, properties, "unknown message type");
            }
            if (root.path("schemaVersion").asInt(-1) != registration.contract().schemaVersion()) {
                return reject(type, properties, "unsupported schema version " + root.path("schemaVersion"));
            }
            if (!Objects.equals(properties.getReceivedExchange(), registration.contract().exchange())
                    || !Objects.equals(properties.getReceivedRoutingKey(), registration.contract().routingKey())) {
                return reject(type, properties, "arrived as " + properties.getReceivedExchange() + "/"
                        + properties.getReceivedRoutingKey() + ", contract requires "
                        + registration.contract().exchange() + "/" + registration.contract().routingKey());
            }
            return dispatch(registration, root, type);
        } catch (JacksonException | IllegalArgumentException malformed) {
            return reject(type, properties, "malformed: " + malformed.getMessage());
        } catch (PermanentMessageException permanent) {
            return reject(type, properties, permanent.getMessage());
        } catch (RuntimeException transientFailure) {
            log.warn("Transient failure consuming {} (delivery {}); the broker will redeliver it", type,
                    properties.getMessageId(), transientFailure);
            count(type, "retry");
            return Settlement.RETRY;
        }
    }

    private <T> Settlement dispatch(Registration<T> registration, JsonNode root, String type) {
        JavaType envelopeType = json.getTypeFactory().constructParametricType(MessageEnvelope.class,
                registration.contract().payloadType());
        MessageEnvelope<T> envelope = json.readValue(json.writeValueAsBytes(root), envelopeType);
        Boolean processed = transactions.execute(status -> {
            if (jdbc.update(DEDUP, consumer, envelope.messageId(), type) == 0) {
                return false;
            }
            registration.handler().handle(envelope);
            return true;
        });
        count(type, Boolean.TRUE.equals(processed) ? "processed" : "duplicate");
        return Settlement.ACK;
    }

    private Settlement reject(String type, MessageProperties properties, String reason) {
        log.error("Rejecting {} (delivery {}) permanently; the broker dead-letters it: {}", type,
                properties.getMessageId(), reason);
        count(type, "rejected");
        return Settlement.REJECT;
    }

    private void count(String type, String outcome) {
        if (meters != null) {
            meters.counter("inbox_messages", "consumer", consumer, "type", type, "outcome", outcome).increment();
        }
    }
}
