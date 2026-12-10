package com.dcp.messaging.inbox;

import com.dcp.events.MessageEnvelope;
import com.dcp.messaging.inbox.InboxHandlers.Registration;
import com.dcp.messaging.tracing.MessageTracing;
import com.rabbitmq.client.Channel;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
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
 *       acknowledged and skipped. A self-transacted handler ({@link InboxHandlers#onSelfTransacted})
 *       instead runs with no transaction open after a check that the message is not yet processed,
 *       and the {@code processed_message} row is inserted once it returns;</li>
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

    /** MDC keys; the same names common-web uses for HTTP requests. */
    static final String CORRELATION_ID = "correlationId";
    static final String MESSAGE_ID = "messageId";

    private static final String PROCESSED =
            "SELECT EXISTS (SELECT 1 FROM processed_message WHERE consumer = ? AND message_id = ?)";

    private final InboxHandlers handlers;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final JsonMapper json;
    private final String consumer;
    private final MeterRegistry meters;
    private final MessageTracing tracing;

    public InboxDispatcher(InboxHandlers handlers, JdbcTemplate jdbc, TransactionTemplate transactions,
                           JsonMapper json, String consumer, MeterRegistry meters) {
        this(handlers, jdbc, transactions, json, consumer, meters, MessageTracing.NONE);
    }

    public InboxDispatcher(InboxHandlers handlers, JdbcTemplate jdbc, TransactionTemplate transactions,
                           JsonMapper json, String consumer, MeterRegistry meters, MessageTracing tracing) {
        this.handlers = handlers;
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.json = json.rebuild().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
        this.consumer = consumer;
        this.meters = meters;
        this.tracing = tracing;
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

    /**
     * Processes one delivery and returns how it must be settled. Never throws. Runs in a consumer
     * span continuing the producer's {@code traceparent} header (ADR-0010), so messages the handler
     * writes stay in the same trace.
     */
    public Settlement process(Message message) {
        MessageProperties properties = message.getMessageProperties();
        Object parent = properties.getHeaders().get(MessageTracing.TRACEPARENT);
        String routingKey = String.valueOf(properties.getReceivedRoutingKey());
        return tracing.consume(parent == null ? null : parent.toString(), "receive " + routingKey,
                Map.of("messaging.system", "rabbitmq",
                        "messaging.destination.name", String.valueOf(properties.getReceivedExchange()),
                        "messaging.rabbitmq.destination.routing_key", routingKey,
                        "messaging.consumer.group.name", consumer),
                () -> settle(message), settlement -> settlement.name().toLowerCase(java.util.Locale.ROOT));
    }

    private Settlement settle(Message message) {
        MessageProperties properties = message.getMessageProperties();
        String queue = properties.getConsumerQueue() == null ? "unknown" : properties.getConsumerQueue();
        String type = "unknown";
        try {
            JsonNode root = json.readTree(message.getBody());
            JsonNode typeNode = root.get("messageType");
            type = typeNode == null || !typeNode.isString() ? "unknown" : typeNode.asString();
            if (!handlers.knows(type)) {
                return reject(queue, type, properties, "unknown message type");
            }
            Registration<?> registration = handlers.find(type, properties.getReceivedExchange(),
                    properties.getReceivedRoutingKey()).orElse(null);
            if (registration == null) {
                return reject(queue, type, properties, "arrived as " + properties.getReceivedExchange() + "/"
                        + properties.getReceivedRoutingKey() + ", contract requires " + handlers.routes(type));
            }
            if (root.path("schemaVersion").asInt(-1) != registration.contract().schemaVersion()) {
                return reject(queue, type, properties, "unsupported schema version " + root.path("schemaVersion"));
            }
            return dispatch(registration, root, queue, type);
        } catch (JacksonException | IllegalArgumentException malformed) {
            return reject(queue, type, properties, "malformed: " + malformed.getMessage());
        } catch (PermanentMessageException permanent) {
            return reject(queue, type, properties, permanent.getMessage());
        } catch (RuntimeException transientFailure) {
            log.warn("Transient failure consuming {} (delivery {}); the broker will redeliver it", type,
                    properties.getMessageId(), transientFailure);
            count(queue, type, "retry");
            return Settlement.RETRY;
        }
    }

    private <T> Settlement dispatch(Registration<T> registration, JsonNode root, String queue, String type) {
        JavaType envelopeType = json.getTypeFactory().constructParametricType(MessageEnvelope.class,
                registration.contract().payloadType());
        MessageEnvelope<T> envelope = json.readValue(json.writeValueAsBytes(root), envelopeType);
        // Log lines written while handling the message carry its correlation and message ids (§10).
        try (MDC.MDCCloseable correlation = MDC.putCloseable(CORRELATION_ID, envelope.correlationId().toString());
             MDC.MDCCloseable id = MDC.putCloseable(MESSAGE_ID, envelope.messageId().toString())) {
            return dispatchInContext(registration, envelope, queue, type);
        }
    }

    private <T> Settlement dispatchInContext(Registration<T> registration, MessageEnvelope<T> envelope, String queue,
                                              String type) {
        if (registration.selfTransacted()) {
            return dispatchSelfTransacted(registration, envelope, queue, type);
        }
        Boolean processed = transactions.execute(status -> {
            if (jdbc.update(DEDUP, consumer, envelope.messageId(), type) == 0) {
                return false;
            }
            registration.handler().handle(envelope);
            return true;
        });
        count(queue, type, Boolean.TRUE.equals(processed) ? "processed" : "duplicate");
        return Settlement.ACK;
    }

    /**
     * No transaction is open while the handler runs, so it holds no inbox row lock and no connection
     * across its remote calls. Two concurrent deliveries of one message may both reach the handler;
     * its own idempotency decides which one has the effect. Any exception settles as usual and leaves
     * no inbox row, so the broker's redelivery reaches the handler again.
     */
    private <T> Settlement dispatchSelfTransacted(Registration<T> registration, MessageEnvelope<T> envelope,
                                                  String queue, String type) {
        if (Boolean.TRUE.equals(jdbc.queryForObject(PROCESSED, Boolean.class, consumer, envelope.messageId()))) {
            count(queue, type, "duplicate");
            return Settlement.ACK;
        }
        registration.handler().handle(envelope);
        // A concurrent delivery of the same message may have recorded it first; this one was then a duplicate.
        count(queue, type, jdbc.update(DEDUP, consumer, envelope.messageId(), type) == 1 ? "processed" : "duplicate");
        return Settlement.ACK;
    }

    private Settlement reject(String queue, String type, MessageProperties properties, String reason) {
        log.error("Rejecting {} (delivery {}) permanently; the broker dead-letters it: {}", type,
                properties.getMessageId(), reason);
        count(queue, type, "rejected");
        return Settlement.REJECT;
    }

    /**
     * {@code messages_consumed_total{queue,consumer,type,outcome}} and, for a delivery the inbox had
     * already recorded, {@code idempotent_duplicates_total{consumer,type}} (PROJECT_SPEC.md §10).
     */
    private void count(String queue, String type, String outcome) {
        if (meters != null) {
            meters.counter("messages_consumed", "queue", queue, "consumer", consumer, "type", type, "outcome",
                    outcome).increment();
            if ("duplicate".equals(outcome)) {
                meters.counter("idempotent_duplicates", "consumer", consumer, "type", type).increment();
            }
        }
    }
}
