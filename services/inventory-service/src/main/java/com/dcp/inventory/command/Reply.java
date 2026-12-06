package com.dcp.inventory.command;

import com.dcp.events.MessageContract;

/** A reply written to the outbox by a command handler ({@code null} payload never occurs). */
public record Reply(MessageContract<?> contract, Object payload) {

    public String type() {
        return contract.messageType();
    }

    @SuppressWarnings("unchecked")
    public <T> T payloadAs(Class<T> type) {
        return (T) payload;
    }
}
