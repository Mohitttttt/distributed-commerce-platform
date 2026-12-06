package com.dcp.catalog;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.MeterRegistry;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.JsonNode;

/**
 * Cache-aside behaviour against the real Valkey (§4.3). A direct SQL change (which bypasses the
 * service and its evictions) shows whether a read was served from the cache or the database.
 */
class ProductCacheIT extends CatalogIntegrationTest {

    @Autowired
    private StringRedisTemplate redis;

    @Autowired
    private MeterRegistry meters;

    @Test
    void productReadsAreServedFromTheCacheAfterTheFirstMiss() {
        String id = createProduct("Cached kettle", "30.00", "ACTIVE", null).json().get("id").asString();
        redis.delete("dcp:catalog:product:v1:" + id);

        api.get("/api/v1/products/" + id, null).assertStatus(200);
        assertThat(redis.hasKey("dcp:catalog:product:v1:" + id)).isTrue();
        assertThat(redis.getExpire("dcp:catalog:product:v1:" + id)).isBetween(1L, 600L);

        jdbc.update("UPDATE products SET name = 'Changed behind the cache' WHERE id = ?::uuid", id);
        assertThat(api.get("/api/v1/products/" + id, null).json().get("name").asString()).isEqualTo("Cached kettle");
        assertThat(meters.get("catalog_cache_requests").tag("cache", "product").tag("result", "hit").counter().count())
                .isPositive();
    }

    @Test
    void aCommittedUpdateRefreshesTheCachedProduct() {
        Api.Response created = createProduct("Teapot", "15.00", "ACTIVE", null);
        String id = created.json().get("id").asString();
        api.get("/api/v1/products/" + id, null).assertStatus(200);

        api.patch("/api/v1/products/" + id, ADMIN, "{\"name\":\"Big teapot\"}", created.header("ETag"))
                .assertStatus(200);

        assertThat(api.get("/api/v1/products/" + id, null).json().get("name").asString()).isEqualTo("Big teapot");
        api.delete("/api/v1/products/" + id, ADMIN, null).assertStatus(204);
        api.get("/api/v1/products/" + id, null).assertStatus(404);
    }

    @Test
    void firstListingPagesAreCachedAndInvalidatedByAnyWrite() {
        String category = createCategory();
        createProduct("Spoon", "2.00", "ACTIVE", category);
        String listing = "/api/v1/products?categoryId=" + category;

        assertThat(names(listing)).containsExactly("Spoon");
        jdbc.update("UPDATE products SET name = 'Changed behind the cache' WHERE category_id = ?::uuid", category);
        assertThat(names(listing)).as("served from the cache").containsExactly("Spoon");

        createProduct("Fork", "3.00", "ACTIVE", null);
        assertThat(names(listing)).as("any product write invalidates cached listings")
                .containsExactly("Changed behind the cache");
    }

    @Test
    void pagesBeyondTheFirstAreNotCached() {
        String category = createCategory();
        createProduct("Plate", "2.00", "ACTIVE", category);
        Set<String> before = redis.keys("dcp:catalog:products:v1:*");

        api.get("/api/v1/products?categoryId=" + category + "&page=3", null).assertStatus(200);

        assertThat(redis.keys("dcp:catalog:products:v1:*")).isEqualTo(before);
    }

    private java.util.List<String> names(String path) {
        JsonNode page = api.get(path, null).assertStatus(200).json();
        return page.get("content").findValuesAsString("name");
    }
}
