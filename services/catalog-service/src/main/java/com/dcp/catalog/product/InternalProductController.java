package com.dcp.catalog.product;

import com.dcp.web.error.ApiException;
import java.math.BigDecimal;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Service-to-service batch read (PROJECT_SPEC.md §4.3, §9.2): Order snapshots name and price at
 * order time. Requires a service token for {@code catalog-service} with {@code catalog.products.read}
 * (SecurityConfig). Never served from the cache: prices come from the database. Products of every
 * status are returned with their status, so the caller decides; unknown ids are listed in
 * {@code missing}. Never routed by the gateway.
 */
@RestController
public class InternalProductController {

    static final int MAX_IDS = 100;

    private final ProductService products;

    public InternalProductController(ProductService products) {
        this.products = products;
    }

    @GetMapping("/internal/v1/products:batch")
    public BatchResponse batch(@RequestParam List<UUID> ids) {
        Set<UUID> requested = new LinkedHashSet<>(ids);
        if (requested.isEmpty() || requested.size() > MAX_IDS) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-query", "Invalid query",
                    "ids must contain between 1 and " + MAX_IDS + " distinct product ids.");
        }
        Map<UUID, ProductView> found = products.findAll(List.copyOf(requested)).stream()
                .collect(Collectors.toMap(ProductView::id, Function.identity()));
        List<ProductSnapshot> snapshots = requested.stream().filter(found::containsKey)
                .map(id -> ProductSnapshot.from(found.get(id))).toList();
        List<UUID> missing = requested.stream().filter(id -> !found.containsKey(id)).toList();
        return new BatchResponse(snapshots, missing);
    }

    public record BatchResponse(List<ProductSnapshot> products, List<UUID> missing) {
    }

    public record ProductSnapshot(UUID id, String sku, String name, BigDecimal price, String currency,
                                  ProductStatus status, long version) {
        static ProductSnapshot from(ProductView view) {
            return new ProductSnapshot(view.id(), view.sku(), view.name(), view.price(), view.currency(),
                    view.status(), view.version());
        }
    }
}
