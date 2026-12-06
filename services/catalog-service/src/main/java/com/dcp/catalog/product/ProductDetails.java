package com.dcp.catalog.product;

import java.math.BigDecimal;
import java.util.UUID;

/** The mutable fields of a product, already validated and normalised. */
public record ProductDetails(String name, String description, BigDecimal price, String currency, UUID categoryId) {
}
