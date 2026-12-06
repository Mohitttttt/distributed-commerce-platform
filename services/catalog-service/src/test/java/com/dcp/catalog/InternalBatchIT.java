package com.dcp.catalog;

import static org.assertj.core.api.Assertions.assertThat;

import com.dcp.test.TestTokens;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;

/** {@code GET /internal/v1/products:batch} accepts only Order's service token for this service (§4.3, §9.2). */
class InternalBatchIT extends CatalogIntegrationTest {

    private static final String ORDER_TOKEN = TOKENS.service("order-service", "catalog-service", "catalog.products.read");

    @Test
    void returnsFreshSnapshotsAndListsMissingIds() {
        String active = createProduct("Snapshot A", "7.25", "ACTIVE", null).json().get("id").asString();
        String draft = createProduct("Snapshot B", "8.00", "DRAFT", null).json().get("id").asString();
        String unknown = UUID.randomUUID().toString();
        api.get("/api/v1/products/" + active, null).assertStatus(200);
        // Changed behind the cache: the batch read must still see it (prices never come from a cache).
        jdbc.update("UPDATE products SET price = 7.50 WHERE id = ?::uuid", active);

        JsonNode body = api.get("/internal/v1/products:batch?ids=" + active + "," + draft + "," + unknown + "," + active,
                ORDER_TOKEN).assertStatus(200).json();

        assertThat(body.get("products").findValuesAsString("id")).containsExactly(active, draft);
        assertThat(body.get("products").get(0).get("price").decimalValue()).isEqualByComparingTo("7.50");
        assertThat(body.get("products").get(1).get("status").asString()).isEqualTo("DRAFT");
        assertThat(body.get("missing")).hasSize(1);
        assertThat(body.get("missing").get(0).asString()).isEqualTo(unknown);
    }

    static Stream<Arguments> refusedTokens() {
        return Stream.of(
                Arguments.of("no token", null, 401),
                Arguments.of("customer token", TOKENS.customer("u-1"), 403),
                Arguments.of("admin token", TOKENS.admin("a-1"), 403),
                Arguments.of("service token without the scope", TOKENS.service("order-service", "catalog-service",
                        "inventory.reservations.read"), 403),
                Arguments.of("service token for another service", TOKENS.service("order-service", "inventory-service",
                        "catalog.products.read"), 401),
                Arguments.of("user token carrying the scope", TOKENS.sign(c -> c.subject("u-1")
                        .audience(TestTokens.USER_AUDIENCE).claim("roles", java.util.List.of("CUSTOMER"))
                        .claim("scope", "catalog.products.read")), 403),
                Arguments.of("forged service token", new TestTokens().service("order-service", "catalog-service",
                        "catalog.products.read"), 401));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("refusedTokens")
    void refusesEveryOtherCaller(String name, String token, int status) {
        Api.Response response = api.get("/internal/v1/products:batch?ids=" + UUID.randomUUID(), token);
        assertThat(response.status()).isEqualTo(status);
        assertThat(response.header("Content-Type")).startsWith("application/problem+json");
    }

    @Test
    void validatesTheIdList() {
        String tooMany = IntStream.range(0, 101).mapToObj(i -> UUID.randomUUID().toString())
                .collect(Collectors.joining(","));
        api.get("/internal/v1/products:batch?ids=" + tooMany, ORDER_TOKEN).assertStatus(400);
        api.get("/internal/v1/products:batch?ids=not-a-uuid", ORDER_TOKEN).assertStatus(400);
        api.get("/internal/v1/products:batch", ORDER_TOKEN).assertStatus(400);
    }
}
