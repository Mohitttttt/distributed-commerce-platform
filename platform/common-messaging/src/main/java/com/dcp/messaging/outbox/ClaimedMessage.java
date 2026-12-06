package com.dcp.messaging.outbox;

import java.util.Map;
import java.util.UUID;

/** A row this relay holds a lease on, with everything needed to publish it. */
public record ClaimedMessage(UUID id, long seq, UUID claimToken, String exchange, String routingKey,
                             String messageType, byte[] body, Map<String, Object> headers) {
}
