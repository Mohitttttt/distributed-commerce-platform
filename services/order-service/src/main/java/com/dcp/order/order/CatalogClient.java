package com.dcp.order.order;

import com.dcp.order.config.OrderProperties;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * Reads the price and name snapshot from Catalog's internal batch endpoint with a service token
 * (PROJECT_SPEC.md §4.5, §9.2). Called before any database transaction (§6.1 principle 2). Each
 * attempt has a 2 s read timeout and one retry is made (F18); then the caller answers 503.
 */
public class CatalogClient {

    private static final Logger log = LoggerFactory.getLogger(CatalogClient.class);

    private final RestClient catalog;
    private final int attempts;

    public CatalogClient(RestClient catalog, OrderProperties.Catalog properties) {
        this.catalog = catalog;
        this.attempts = properties.attempts();
    }

    public record ProductSnapshot(UUID id, String sku, String name, BigDecimal price, String currency, String status,
                                  long version) {
    }

    public record BatchResponse(List<ProductSnapshot> products, List<UUID> missing) {
    }

    /** Raised when Catalog cannot answer within the attempt budget (F18). */
    public static class CatalogUnavailableException extends RuntimeException {
        CatalogUnavailableException(Throwable cause) {
            super("Catalog unavailable", cause);
        }
    }

    public BatchResponse snapshot(List<UUID> productIds) {
        String ids = productIds.stream().map(UUID::toString).collect(Collectors.joining(","));
        RestClientException last = null;
        for (int attempt = 1; attempt <= attempts; attempt++) {
            try {
                BatchResponse response = catalog.get().uri("/internal/v1/products:batch?ids={ids}", ids)
                        .retrieve().body(BatchResponse.class);
                if (response != null) {
                    return response;
                }
            } catch (RestClientException e) {
                last = e;
                log.warn("Catalog batch read failed (attempt {} of {}): {}", attempt, attempts, e.getClass().getSimpleName());
            }
        }
        throw new CatalogUnavailableException(last);
    }
}
