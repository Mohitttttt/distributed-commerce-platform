package com.dcp.catalog.product;

import com.dcp.web.error.ApiException;
import java.math.BigDecimal;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;

/**
 * A validated listing query (§4.3, §11): {@code size} 1–100, sort only on whitelisted fields,
 * ties broken by id so pages are stable.
 */
public record ProductQuery(String text, UUID categoryId, BigDecimal minPrice, BigDecimal maxPrice,
                           ProductStatus status, int page, int size, String sortField, Sort.Direction direction) {

    public static final int MAX_SIZE = 100;
    public static final int MAX_PAGE = 10_000;
    private static final Map<String, String> SORTABLE = Map.of(
            "name", "name", "price", "price", "createdAt", "createdAt", "sku", "sku");

    public static ProductQuery parse(String text, UUID categoryId, BigDecimal minPrice, BigDecimal maxPrice,
                                     ProductStatus status, Integer page, Integer size, String sort) {
        int p = page == null ? 0 : page;
        int s = size == null ? 20 : size;
        if (p < 0 || p > MAX_PAGE) {
            throw invalid("page must be between 0 and " + MAX_PAGE);
        }
        if (s < 1 || s > MAX_SIZE) {
            throw invalid("size must be between 1 and " + MAX_SIZE);
        }
        if (minPrice != null && maxPrice != null && minPrice.compareTo(maxPrice) > 0) {
            throw invalid("minPrice must not exceed maxPrice");
        }
        String field = "createdAt";
        Sort.Direction direction = Sort.Direction.DESC;
        if (sort != null && !sort.isBlank()) {
            String[] parts = sort.split(",", -1);
            if (parts.length > 2 || !SORTABLE.containsKey(parts[0])) {
                throw invalid("sort must be one of " + SORTABLE.keySet().stream().sorted().toList()
                        + ", optionally followed by ,asc or ,desc");
            }
            field = parts[0];
            direction = Sort.Direction.ASC;
            if (parts.length == 2) {
                direction = switch (parts[1].toLowerCase(Locale.ROOT)) {
                    case "asc" -> Sort.Direction.ASC;
                    case "desc" -> Sort.Direction.DESC;
                    default -> throw invalid("sort direction must be asc or desc");
                };
            }
        }
        String normalisedText = text == null || text.isBlank() ? null : text.strip();
        if (normalisedText != null && normalisedText.length() > 100) {
            throw invalid("q must be at most 100 characters");
        }
        return new ProductQuery(normalisedText, categoryId, minPrice, maxPrice, status, p, s, field, direction);
    }

    public ProductQuery withStatus(ProductStatus newStatus) {
        return new ProductQuery(text, categoryId, minPrice, maxPrice, newStatus, page, size, sortField, direction);
    }

    public Pageable pageable() {
        return PageRequest.of(page, size, Sort.by(direction, SORTABLE.get(sortField)).and(Sort.by("id")));
    }

    /** Canonical form used as the cache key: equal queries map to the same key. */
    public String canonical() {
        return "q=" + (text == null ? "" : text.toLowerCase(Locale.ROOT))
                + "|c=" + (categoryId == null ? "" : categoryId)
                + "|min=" + (minPrice == null ? "" : minPrice.stripTrailingZeros().toPlainString())
                + "|max=" + (maxPrice == null ? "" : maxPrice.stripTrailingZeros().toPlainString())
                + "|s=" + status + "|p=" + page + "|n=" + size + "|o=" + sortField + "," + direction;
    }

    private static ApiException invalid(String detail) {
        return new ApiException(HttpStatus.BAD_REQUEST, "invalid-query", "Invalid query", detail);
    }
}
