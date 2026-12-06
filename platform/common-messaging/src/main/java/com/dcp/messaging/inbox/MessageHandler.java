package com.dcp.messaging.inbox;

import com.dcp.events.MessageEnvelope;

/**
 * Handles one message type. It runs inside the consumer's database transaction, together with the
 * {@code processed_message} insert, so its effects and outbox rows commit atomically with the
 * deduplication record (PROJECT_SPEC.md §8.2). A handler registered with
 * {@link InboxHandlers#onSelfTransacted} runs with no transaction open instead and must be idempotent
 * by itself.
 */
@FunctionalInterface
public interface MessageHandler<T> {

    void handle(MessageEnvelope<T> envelope);
}
