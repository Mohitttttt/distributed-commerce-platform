package com.dcp.catalog.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Catalog cache settings (PROJECT_SPEC.md §4.3, prefix {@code dcp.catalog}).
 *
 * @param productTtl       TTL of a cached product; also the staleness bound if an eviction is lost
 * @param listTtl          TTL of a cached listing page
 * @param cachedListPages  listing pages {@code 0 .. n-1} are cached ("first pages")
 * @param cacheCooldown    after a cache error the cache is bypassed for this long
 */
@ConfigurationProperties("dcp.catalog")
public record CatalogProperties(Duration productTtl, Duration listTtl, Integer cachedListPages,
                                Duration cacheCooldown) {

    public CatalogProperties {
        productTtl = productTtl == null ? Duration.ofMinutes(10) : productTtl;
        listTtl = listTtl == null ? Duration.ofMinutes(2) : listTtl;
        cachedListPages = cachedListPages == null ? 3 : cachedListPages;
        cacheCooldown = cacheCooldown == null ? Duration.ofSeconds(5) : cacheCooldown;
    }
}
