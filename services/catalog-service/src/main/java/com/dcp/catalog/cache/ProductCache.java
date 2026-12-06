package com.dcp.catalog.cache;

import com.dcp.catalog.config.CatalogProperties;
import com.dcp.catalog.product.PageResponse;
import com.dcp.catalog.product.ProductQuery;
import com.dcp.catalog.product.ProductView;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Cache-aside for products and the first listing pages (PROJECT_SPEC.md §4.3), in Valkey.
 *
 * <ul>
 *   <li><b>Reads</b> populate with {@code SET NX}: a reader holding an older database snapshot can
 *       never overwrite a value written after a commit.</li>
 *   <li><b>Writes</b> refresh the product entry after commit (write-through, plain {@code SET}) and
 *       bump the listing generation; listing keys embed the generation, so every cached page is
 *       invalidated at once and old keys simply expire.</li>
 *   <li><b>Failures</b> never reach the caller: every operation falls back to the database, and
 *       after an error the cache is bypassed for {@code cache-cooldown} so an outage does not add
 *       a timeout to every request. If an eviction is lost, staleness is bounded by the TTL.</li>
 * </ul>
 */
@Component
public class ProductCache {

    private static final Logger log = LoggerFactory.getLogger(ProductCache.class);
    static final String PRODUCT_PREFIX = "dcp:catalog:product:v1:";
    static final String LIST_PREFIX = "dcp:catalog:products:v1:";
    static final String GENERATION_KEY = "dcp:catalog:products:generation";
    private static final TypeReference<PageResponse<ProductView>> PAGE = new TypeReference<>() { };

    private final StringRedisTemplate redis;
    private final JsonMapper json;
    private final CatalogProperties properties;
    private final Clock clock;
    private final MeterRegistry meters;
    private volatile long bypassUntil;

    public ProductCache(StringRedisTemplate redis, JsonMapper json, CatalogProperties properties, Clock clock,
                        MeterRegistry meters) {
        this.redis = redis;
        this.json = json;
        this.properties = properties;
        this.clock = clock;
        this.meters = meters;
    }

    public Optional<ProductView> get(UUID id) {
        Optional<ProductView> hit = attempt("get", () -> Optional.ofNullable(redis.opsForValue().get(PRODUCT_PREFIX + id))
                .map(text -> json.readValue(text, ProductView.class))).flatMap(o -> o);
        record("product", hit.isPresent());
        return hit;
    }

    public void putIfAbsent(ProductView view) {
        attempt("put", () -> redis.opsForValue().setIfAbsent(PRODUCT_PREFIX + view.id(), json.writeValueAsString(view),
                properties.productTtl()));
    }

    /** After a committed write: refresh the product and invalidate every cached listing page. */
    public void refreshAfterWrite(ProductView view) {
        attempt("refresh", () -> {
            redis.opsForValue().set(PRODUCT_PREFIX + view.id(), json.writeValueAsString(view), properties.productTtl());
            return redis.opsForValue().increment(GENERATION_KEY);
        }).ifPresentOrElse(ok -> { }, () -> meters.counter("catalog_cache_evictions_lost").increment());
    }

    /** Looks up a listing page; the returned generation must be passed back to {@link #storePage}. */
    public PageLookup lookupPage(ProductQuery query) {
        if (query.page() >= properties.cachedListPages()) {
            return PageLookup.UNCACHEABLE;
        }
        Optional<PageLookup> lookup = attempt("list-get", () -> {
            String generation = redis.opsForValue().get(GENERATION_KEY);
            String key = listKey(query, generation == null ? "0" : generation);
            String text = redis.opsForValue().get(key);
            return new PageLookup(key, text == null ? null : json.readValue(text, PAGE));
        });
        PageLookup result = lookup.orElse(PageLookup.UNCACHEABLE);
        if (result.key() != null) {
            record("listing", result.page() != null);
        }
        return result;
    }

    public void storePage(PageLookup lookup, PageResponse<ProductView> page) {
        if (lookup.key() != null) {
            attempt("list-put", () -> redis.opsForValue().setIfAbsent(lookup.key(), json.writeValueAsString(page),
                    properties.listTtl()));
        }
    }

    /** The cache key for a listing page (null when the page is not cached) and the cached value, if any. */
    public record PageLookup(String key, PageResponse<ProductView> page) {
        static final PageLookup UNCACHEABLE = new PageLookup(null, null);
    }

    private <T> Optional<T> attempt(String operation, Supplier<T> action) {
        if (clock.millis() < bypassUntil) {
            meters.counter("catalog_cache_bypassed", "operation", operation).increment();
            return Optional.empty();
        }
        try {
            return Optional.ofNullable(action.get());
        } catch (RuntimeException e) {
            bypassUntil = clock.millis() + properties.cacheCooldown().toMillis();
            meters.counter("catalog_cache_errors", "operation", operation).increment();
            log.warn("Product cache {} failed ({}); serving from the database for {}", operation, e.toString(),
                    properties.cacheCooldown());
            return Optional.empty();
        }
    }

    private void record(String cache, boolean hit) {
        meters.counter("catalog_cache_requests", "cache", cache, "result", hit ? "hit" : "miss").increment();
    }

    private static String listKey(ProductQuery query, String generation) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(query.canonical().getBytes(StandardCharsets.UTF_8));
            return LIST_PREFIX + "g" + generation + ":" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
