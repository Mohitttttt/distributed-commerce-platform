package com.dcp.messaging.outbox;

import com.dcp.messaging.tracing.MessageTracing;
import com.dcp.events.MessageContract;
import com.dcp.events.MessageEnvelope;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;

/**
 * Writes a message to the outbox in the caller's database transaction (PROJECT_SPEC.md §7.3).
 * This is the only way business code publishes (AGENTS.md): the row commits or rolls back with the
 * state change, and the relay publishes it later.
 *
 * <p><b>Ordering contract.</b> Rows of one aggregate are published in insertion order
 * ({@code seq}). Callers must therefore hold the aggregate's row lock (flush the update, or lock
 * it) <em>before</em> appending, so that two transactions on the same aggregate append in the order
 * they commit.
 */
public class OutboxWriter {

    private static final String INSERT = """
            INSERT INTO outbox_message (id, aggregate_type, aggregate_id, message_type, exchange, routing_key,
                                        payload, headers)
            VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb)
            """;

    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    private final Clock clock;
    private final OutboxProperties properties;
    private final MessageTracing tracing;

    public OutboxWriter(JdbcTemplate jdbc, JsonMapper json, Clock clock, OutboxProperties properties) {
        this(jdbc, json, clock, properties, MessageTracing.NONE);
    }

    public OutboxWriter(JdbcTemplate jdbc, JsonMapper json, Clock clock, OutboxProperties properties,
                        MessageTracing tracing) {
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
        this.properties = properties;
        this.tracing = tracing;
    }

    /**
     * Appends one message and returns its {@code messageId}.
     *
     * @throws IllegalStateException    when no transaction is active (the row would commit alone)
     * @throws MessageTooLargeException when the envelope exceeds the broker's size limit (§7.5); the
     *                                  business transaction must fail rather than leave an
     *                                  unpublishable row
     */
    public <T> UUID append(MessageContract<T> contract, String aggregateType, String aggregateId, T payload,
                           UUID correlationId, UUID causationId) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Outbox rows must be written inside the business transaction");
        }
        UUID messageId = MessageIds.next(clock);
        // The span that writes the message: the relay publishes it as the parent of its producer span.
        String traceparent = tracing.currentTraceparent();
        MessageEnvelope<T> envelope = new MessageEnvelope<>(messageId, contract.messageType(),
                contract.schemaVersion(), clock.instant(), properties.producer(), correlationId, causationId,
                aggregateType, aggregateId, traceparent, payload);
        String body = json.writeValueAsString(envelope);
        int size = body.getBytes(StandardCharsets.UTF_8).length;
        if (size > properties.maxMessageBytes()) {
            throw new MessageTooLargeException(contract.messageType(), size, properties.maxMessageBytes());
        }
        Map<String, Object> headers = new LinkedHashMap<>();
        headers.put("messageId", messageId.toString());
        headers.put("messageType", contract.messageType());
        headers.put("schemaVersion", contract.schemaVersion());
        headers.put("correlationId", correlationId.toString());
        if (traceparent != null) {
            headers.put(MessageTracing.TRACEPARENT, traceparent);
        }
        jdbc.update(INSERT, messageId, aggregateType, aggregateId, contract.messageType(), contract.exchange(),
                contract.routingKey(), body, json.writeValueAsString(headers));
        return messageId;
    }

    /** Raised before any row is written when an envelope cannot be published (§7.5). */
    public static final class MessageTooLargeException extends RuntimeException {
        public MessageTooLargeException(String messageType, int size, int limit) {
            super(messageType + " envelope is " + size + " bytes; the limit is " + limit);
        }
    }
}
