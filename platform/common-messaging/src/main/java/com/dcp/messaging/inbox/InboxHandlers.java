package com.dcp.messaging.inbox;

import com.dcp.events.MessageContract;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The message types a service consumes. A message is dispatched only when its {@code messageType}
 * is registered <em>and</em> it arrived on the exchange and routing key of that contract: the
 * broker's per-user topic permissions decide who may publish a routing key (§7.1), so a message's
 * type is never trusted on the strength of its own envelope.
 *
 * <p>Several contracts may share a message type when different publishers send it (Inventory's and
 * Payment's {@code OrderFenced}); they must then differ in exchange or routing key, which selects
 * the contract.
 *
 * <p>A handler registered with {@link #on} runs inside the consumer's transaction, together with the
 * {@code processed_message} insert. A handler that must call a remote system (SMTP, HTTP) is
 * registered with {@link #onSelfTransacted} instead: no transaction is open while it runs (AGENTS.md:
 * no remote calls inside a database transaction), so it must be idempotent per {@code messageId} by
 * itself and commit its own short transactions. The inbox row is written only after it returns, so
 * a failure still settles as a retry or a rejection, exactly as for an in-transaction handler.
 */
public final class InboxHandlers {

    private final Map<String, List<Registration<?>>> byType = new LinkedHashMap<>();

    public <T> InboxHandlers on(MessageContract<T> contract, MessageHandler<T> handler) {
        return add(contract, handler, false);
    }

    /** Registers a handler that runs with no transaction open; see the class comment. */
    public <T> InboxHandlers onSelfTransacted(MessageContract<T> contract, MessageHandler<T> handler) {
        return add(contract, handler, true);
    }

    private <T> InboxHandlers add(MessageContract<T> contract, MessageHandler<T> handler, boolean selfTransacted) {
        List<Registration<?>> registrations = byType.computeIfAbsent(contract.messageType(), t -> new ArrayList<>());
        boolean duplicate = registrations.stream().anyMatch(r -> r.contract().exchange().equals(contract.exchange())
                && r.contract().routingKey().equals(contract.routingKey()));
        if (duplicate) {
            throw new IllegalStateException("Duplicate handler for " + contract.messageType() + " on "
                    + contract.exchange() + "/" + contract.routingKey());
        }
        registrations.add(new Registration<>(contract, handler, selfTransacted));
        return this;
    }

    /** Whether any contract of this type is registered. */
    boolean knows(String messageType) {
        return byType.containsKey(messageType);
    }

    /** The contract of this type for the exchange and routing key the broker delivered it on. */
    Optional<Registration<?>> find(String messageType, String exchange, String routingKey) {
        return byType.getOrDefault(messageType, List.of()).stream()
                .filter(r -> r.contract().exchange().equals(exchange) && r.contract().routingKey().equals(routingKey))
                .findFirst();
    }

    /** The routes registered for a type, for diagnostics. */
    String routes(String messageType) {
        return byType.getOrDefault(messageType, List.of()).stream()
                .map(r -> r.contract().exchange() + "/" + r.contract().routingKey())
                .reduce((a, b) -> a + ", " + b).orElse("");
    }

    record Registration<T>(MessageContract<T> contract, MessageHandler<T> handler, boolean selfTransacted) {
    }
}
