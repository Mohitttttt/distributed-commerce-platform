package com.dcp.catalog;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** The cache is unreachable for the whole context: reads and writes still work from PostgreSQL (§4.3, R7). */
class CatalogRedisDownIT extends AbstractCatalogIT {

    private static final int CLOSED_PORT = closedPort();

    @Autowired
    private MeterRegistry meters;

    @DynamicPropertySource
    static void unreachableRedis(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", () -> "127.0.0.1");
        registry.add("spring.data.redis.port", () -> CLOSED_PORT);
        registry.add("spring.data.redis.password", () -> "unused");
    }

    @Test
    void readsAndWritesDegradeToTheDatabaseNeverToErrors() {
        String category = createCategory();
        Api.Response created = createProduct("Resilient bowl", "8.00", "ACTIVE", category);
        String id = created.json().get("id").asString();

        assertThat(api.get("/api/v1/products/" + id, null).assertStatus(200).json().get("name").asString())
                .isEqualTo("Resilient bowl");
        assertThat(api.get("/api/v1/products?categoryId=" + category, null).assertStatus(200)
                .json().get("content").size()).isEqualTo(1);
        api.patch("/api/v1/products/" + id, ADMIN, "{\"price\":9}", created.header("ETag")).assertStatus(200);
        assertThat(api.get("/api/v1/products/" + id, null).json().get("price").decimalValue())
                .isEqualByComparingTo("9.00");

        assertThat(meters.find("catalog_cache_errors").counters()).isNotEmpty();
        assertThat(api.get("/actuator/health/readiness", null).status()).isEqualTo(200);
    }

    private static int closedPort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
