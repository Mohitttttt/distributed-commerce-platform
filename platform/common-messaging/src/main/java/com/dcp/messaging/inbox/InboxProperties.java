package com.dcp.messaging.inbox;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Consumer settings ({@code dcp.inbox.*}).
 *
 * @param consumer        name recorded in {@code processed_message}; required
 * @param queues          queues to consume; they must already exist (checked passively at start)
 * @param listenerEnabled start the listener container with the application
 * @param concurrency     consumers per queue set
 * @param prefetch        unacknowledged deliveries per consumer
 */
@ConfigurationProperties("dcp.inbox")
public record InboxProperties(String consumer, List<String> queues, Boolean listenerEnabled, Integer concurrency,
                              Integer prefetch) {

    public InboxProperties {
        if (consumer == null || consumer.isBlank()) {
            throw new IllegalArgumentException("dcp.inbox.consumer is required");
        }
        if (queues == null || queues.isEmpty()) {
            throw new IllegalArgumentException("dcp.inbox.queues must name at least one queue");
        }
        queues = List.copyOf(queues);
        listenerEnabled = listenerEnabled == null || listenerEnabled;
        concurrency = concurrency == null ? 2 : concurrency;
        prefetch = prefetch == null ? 10 : prefetch;
        if (concurrency < 1 || concurrency > 16 || prefetch < 1 || prefetch > 250) {
            throw new IllegalArgumentException("dcp.inbox.concurrency must be 1..16 and prefetch 1..250");
        }
    }
}
