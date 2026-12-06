package com.dcp.events.catalog;

import com.dcp.events.Exchanges;
import com.dcp.events.MessageContract;

/** Catalog product events (docs/events.md). Routing keys match catalog-service's topic permission. */
public final class CatalogEvents {

    public static final String AGGREGATE_TYPE = "Product";

    public static final MessageContract<ProductEventPayload> PRODUCT_CREATED = new MessageContract<>(
            "ProductCreated", 1, Exchanges.EVENTS, "catalog.product-created", ProductEventPayload.class);
    public static final MessageContract<ProductEventPayload> PRODUCT_UPDATED = new MessageContract<>(
            "ProductUpdated", 1, Exchanges.EVENTS, "catalog.product-updated", ProductEventPayload.class);
    public static final MessageContract<ProductEventPayload> PRODUCT_ARCHIVED = new MessageContract<>(
            "ProductArchived", 1, Exchanges.EVENTS, "catalog.product-archived", ProductEventPayload.class);

    private CatalogEvents() {
    }
}
