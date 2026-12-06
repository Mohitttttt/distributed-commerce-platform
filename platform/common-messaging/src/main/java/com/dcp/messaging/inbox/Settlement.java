package com.dcp.messaging.inbox;

/** How a delivery is settled (PROJECT_SPEC.md §7.4). Failures never use {@code basic.nack}. */
public enum Settlement {
    /** Processed, or a duplicate of a processed message: {@code basic.ack}. */
    ACK,
    /** Transient failure: {@code basic.reject(requeue=true)}; the broker delays and redelivers. */
    RETRY,
    /** Permanent failure: {@code basic.reject(requeue=false)}; the broker dead-letters it. */
    REJECT
}
