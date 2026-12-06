package com.dcp.messaging.outbox;

import java.time.Duration;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Outbox settings (PROJECT_SPEC.md §7.3, prefix {@code dcp.outbox}).
 *
 * @param producer               service name written into every envelope
 * @param relayEnabled           whether this instance runs the background relay
 * @param relayId                identity recorded in {@code claimed_by}; defaults to producer + random suffix
 * @param batchSize              rows claimed per relay cycle
 * @param claimTtl               claim lease, computed with database time
 * @param pollInterval           pause between relay cycles once the outbox is drained
 * @param confirmTimeout         wait for a publisher confirm before the outcome counts as ambiguous
 * @param backoffBase            first retry delay after a definite publish failure
 * @param backoffMax             retry delay cap (exponential, capped)
 * @param retention              published rows older than this are purged
 * @param purgeInterval          how often the retention job runs
 * @param maxMessageBytes        serialized envelope limit; the broker refuses messages over 128 KiB (§7.5)
 * @param subscriberOptionalRoutes routes ({@code exchange/routing-key}) whose messages may
 *                               legitimately have no subscriber yet: an unroutable message on such a
 *                               route is recorded as published (and counted) instead of being retried
 *                               for ever. Every other unroutable message is retried (ADR-0005)
 */
@ConfigurationProperties("dcp.outbox")
public record OutboxProperties(
        String producer,
        Boolean relayEnabled,
        String relayId,
        Integer batchSize,
        Duration claimTtl,
        Duration pollInterval,
        Duration confirmTimeout,
        Duration backoffBase,
        Duration backoffMax,
        Duration retention,
        Duration purgeInterval,
        Integer maxMessageBytes,
        Set<String> subscriberOptionalRoutes) {

    /** Leaves room under the broker's 131072-byte limit for AMQP properties and headers. */
    public static final int DEFAULT_MAX_MESSAGE_BYTES = 120 * 1024;

    public OutboxProperties {
        if (producer == null || producer.isBlank()) {
            throw new IllegalArgumentException("dcp.outbox.producer is required");
        }
        relayEnabled = relayEnabled == null || relayEnabled;
        relayId = relayId == null || relayId.isBlank()
                ? producer + "-" + java.util.UUID.randomUUID().toString().substring(0, 8)
                : relayId;
        batchSize = positive(batchSize, 50, "batch-size");
        claimTtl = positive(claimTtl, Duration.ofSeconds(30), "claim-ttl");
        pollInterval = positive(pollInterval, Duration.ofMillis(500), "poll-interval");
        confirmTimeout = positive(confirmTimeout, Duration.ofSeconds(10), "confirm-timeout");
        backoffBase = positive(backoffBase, Duration.ofSeconds(1), "backoff-base");
        backoffMax = positive(backoffMax, Duration.ofMinutes(5), "backoff-max");
        retention = positive(retention, Duration.ofDays(7), "retention");
        purgeInterval = positive(purgeInterval, Duration.ofHours(1), "purge-interval");
        maxMessageBytes = positive(maxMessageBytes, DEFAULT_MAX_MESSAGE_BYTES, "max-message-bytes");
        if (maxMessageBytes > 131072) {
            throw new IllegalArgumentException("dcp.outbox.max-message-bytes must not exceed the broker's 131072");
        }
        if (confirmTimeout.compareTo(claimTtl) >= 0) {
            throw new IllegalArgumentException("dcp.outbox.confirm-timeout must be shorter than claim-ttl");
        }
        subscriberOptionalRoutes = subscriberOptionalRoutes == null ? Set.of() : Set.copyOf(subscriberOptionalRoutes);
        for (String route : subscriberOptionalRoutes) {
            int slash = route.indexOf('/');
            if (slash <= 0 || slash == route.length() - 1 || route.indexOf('/', slash + 1) >= 0) {
                throw new IllegalArgumentException("dcp.outbox.subscriber-optional-routes entries must be "
                        + "'exchange/routing-key', got '" + route + "'");
            }
        }
    }

    public OutboxProperties withBatchSize(int size) {
        return new OutboxProperties(producer, relayEnabled, relayId, size, claimTtl, pollInterval, confirmTimeout,
                backoffBase, backoffMax, retention, purgeInterval, maxMessageBytes, subscriberOptionalRoutes);
    }

    /** Whether a message on this route may be unroutable without being retried. */
    public boolean subscriberOptional(String exchange, String routingKey) {
        return subscriberOptionalRoutes.contains(exchange + "/" + routingKey);
    }

    public static OutboxProperties defaults(String producer) {
        return new OutboxProperties(producer, null, null, null, null, null, null, null, null, null, null, null,
                null);
    }

    private static int positive(Integer value, int fallback, String name) {
        int result = value == null ? fallback : value;
        if (result <= 0) {
            throw new IllegalArgumentException("dcp.outbox." + name + " must be positive");
        }
        return result;
    }

    private static Duration positive(Duration value, Duration fallback, String name) {
        Duration result = value == null ? fallback : value;
        if (result.isNegative() || result.isZero()) {
            throw new IllegalArgumentException("dcp.outbox." + name + " must be positive");
        }
        return result;
    }
}
