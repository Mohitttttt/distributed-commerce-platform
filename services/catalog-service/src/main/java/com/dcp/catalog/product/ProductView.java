package com.dcp.catalog.product;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** The product representation returned by the API and stored in the cache. */
public record ProductView(UUID id, String sku, String name, String description, BigDecimal price, String currency,
                          ProductStatus status, UUID categoryId, Instant createdAt, Instant updatedAt,
                          long version) {

    public static ProductView from(Product product) {
        ProductDetails d = product.details();
        return new ProductView(product.id(), product.sku(), d.name(), d.description(), d.price(), d.currency(),
                product.status(), d.categoryId(), product.createdAt(), product.updatedAt(), product.version());
    }

    /** Strong validator for {@code ETag}/{@code If-Match} (§11). */
    public String etag() {
        return "\"" + version + "\"";
    }
}
