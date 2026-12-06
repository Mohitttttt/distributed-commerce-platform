package com.dcp.events;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * The envelope every command, reply and event travels in (PROJECT_SPEC.md §7.2). {@code payload}
 * is the message-specific body; consumers deduplicate on {@code messageId}.
 *
 * @param messageId     unique per message (UUIDv7)
 * @param messageType   contract name, e.g. {@code ProductCreated}
 * @param schemaVersion contract version; changes within a version are additive only
 * @param occurredAt    UTC time of the state change
 * @param producer      publishing service (informational only, never used for authorization)
 * @param correlationId business flow id
 * @param causationId   {@code messageId} of the message that caused this one, if any
 * @param aggregateType aggregate the message concerns
 * @param aggregateId   id of that aggregate
 * @param traceparent   W3C trace context, if any
 */
public record MessageEnvelope<T>(
        UUID messageId,
        String messageType,
        int schemaVersion,
        Instant occurredAt,
        String producer,
        UUID correlationId,
        UUID causationId,
        String aggregateType,
        String aggregateId,
        String traceparent,
        T payload) {

    public MessageEnvelope {
        Objects.requireNonNull(messageId, "messageId");
        requireText(messageType, "messageType");
        if (schemaVersion < 1) {
            throw new IllegalArgumentException("schemaVersion must be >= 1");
        }
        Objects.requireNonNull(occurredAt, "occurredAt");
        requireText(producer, "producer");
        Objects.requireNonNull(correlationId, "correlationId");
        requireText(aggregateType, "aggregateType");
        requireText(aggregateId, "aggregateId");
        Objects.requireNonNull(payload, "payload");
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " is required");
        }
    }
}
