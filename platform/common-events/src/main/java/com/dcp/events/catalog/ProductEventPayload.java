package com.dcp.events.catalog;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Snapshot of a product carried by every catalog product event (schema version 1). Consumers
 * apply events idempotently and use {@code version} to ignore an older snapshot that arrives after
 * a newer one (delivery is at-least-once and unordered across aggregates, §7.3).
 */
public record ProductEventPayload(
        UUID productId,
        String sku,
        String name,
        BigDecimal price,
        String currency,
        String status,
        UUID categoryId,
        long version,
        Instant updatedAt) {
}
