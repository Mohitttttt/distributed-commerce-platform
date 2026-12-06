package com.dcp.messaging.inbox;

/**
 * A message that can never be processed (validation failure, contract violation). The consumer
 * settles it with {@code basic.reject(requeue=false)}, so the broker dead-letters it at once
 * (PROJECT_SPEC.md §7.4). Any other exception is treated as transient and retried by the broker.
 */
public class PermanentMessageException extends RuntimeException {

    public PermanentMessageException(String message) {
        super(message);
    }
}
