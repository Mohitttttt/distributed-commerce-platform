package com.dcp.messaging.inbox;

import com.dcp.events.MessageContract;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * The message types a service consumes. A message is dispatched only when its {@code messageType}
 * is registered <em>and</em> it arrived on the exchange and routing key of that contract: the
 * broker's per-user topic permissions decide who may publish a routing key (§7.1), so a message's
 * type is never trusted on the strength of its own envelope.
 */
public final class InboxHandlers {

    private final Map<String, Registration<?>> byType = new LinkedHashMap<>();

    public <T> InboxHandlers on(MessageContract<T> contract, MessageHandler<T> handler) {
        if (byType.putIfAbsent(contract.messageType(), new Registration<>(contract, handler)) != null) {
            throw new IllegalStateException("Duplicate handler for " + contract.messageType());
        }
        return this;
    }

    Optional<Registration<?>> find(String messageType) {
        return Optional.ofNullable(byType.get(messageType));
    }

    record Registration<T>(MessageContract<T> contract, MessageHandler<T> handler) {
    }
}
