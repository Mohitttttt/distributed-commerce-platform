package com.dcp.catalog;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** Product CRUD, paging, validation, authorization and optimistic concurrency (§4.3, §11). */
class ProductApiIT extends CatalogIntegrationTest {

    @Test
    void adminCreatesAProductWithLocationAndEtag() {
        String sku = uniqueSku();
        Api.Response created = api.post("/api/v1/products", ADMIN,
                productJson(sku, "  Blue Mug ", "12.5", "ACTIVE", null)).assertStatus(201);

        JsonNode body = created.json();
        assertThat(body.get("sku").asString()).isEqualTo(sku);
        assertThat(body.get("name").asString()).isEqualTo("Blue Mug");
        assertThat(body.get("price").decimalValue()).isEqualByComparingTo("12.50");
        assertThat(body.get("status").asString()).isEqualTo("ACTIVE");
        assertThat(body.get("id").asString()).matches("[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-.*");
        assertThat(created.header("Location")).isEqualTo("/api/v1/products/" + body.get("id").asString());
        assertThat(created.header("ETag")).isEqualTo("\"" + body.get("version").asLong() + "\"");
    }

    @Test
    void invalidProductsAreRejectedWithFieldErrors() {
        Api.Response invalid = api.post("/api/v1/products", ADMIN,
                productJson("bad sku", "", "-1", null, null)).assertStatus(400);
        assertThat(invalid.header("Content-Type")).startsWith("application/problem+json");
        assertThat(invalid.json().get("errors").findValuesAsString("field")).contains("sku", "name", "price");

        api.post("/api/v1/products", ADMIN, productJson(uniqueSku(), "X", "1.00", null, null)
                .replace("\"EUR\"", "\"XYZ\"")).assertStatus(400);
        api.post("/api/v1/products", ADMIN, productJson(uniqueSku(), "X", "1.00", "ARCHIVED", null)).assertStatus(400);
        api.post("/api/v1/products", ADMIN, productJson(uniqueSku(), "X", "1.00", null,
                "0193a1b2-7c4d-7e8f-9a0b-1c2d3e4f5a6b")).assertStatus(400);
        api.post("/api/v1/products", ADMIN, productJson(uniqueSku(), "X", "1.001", null, null)).assertStatus(400);
        api.post("/api/v1/products", ADMIN, "{\"sku\":\"ABC-1\",\"unknown\":1}").assertStatus(400);
    }

    @Test
    void skusAreUnique() {
        String sku = uniqueSku();
        api.post("/api/v1/products", ADMIN, productJson(sku, "One", "1.00", null, null)).assertStatus(201);
        Api.Response duplicate = api.post("/api/v1/products", ADMIN, productJson(sku, "Two", "1.00", null, null))
                .assertStatus(409);
        assertThat(duplicate.body()).contains("urn:problem-type:dcp:sku-exists");
    }

    @Test
    void writesNeedAnAdministrator() {
        String body = productJson(uniqueSku(), "Nope", "1.00", null, null);
        api.post("/api/v1/products", null, body).assertStatus(401);
        api.post("/api/v1/products", CUSTOMER, body).assertStatus(403);
        api.post("/api/v1/products", TOKENS.service("order-service", "catalog-service", "catalog.products.read"), body)
                .assertStatus(403);
        api.post("/api/v1/categories", CUSTOMER, "{\"name\":\"x\"}").assertStatus(403);
    }

    @Test
    void onlyActiveProductsArePublic() {
        String draft = createProduct("Draft thing", "3.00", "DRAFT", null).json().get("id").asString();

        api.get("/api/v1/products/" + draft, null).assertStatus(404);
        api.get("/api/v1/products/" + draft, CUSTOMER).assertStatus(404);
        api.get("/api/v1/products/" + draft, ADMIN).assertStatus(200);
        api.get("/api/v1/products?status=DRAFT", CUSTOMER).assertStatus(403);
        api.get("/api/v1/products/not-a-uuid", null).assertStatus(400);
    }

    @Test
    void listingsArePagedFilteredAndSortedOnWhitelistedFields() {
        String category = createCategory();
        for (String price : List.of("5.00", "1.00", "3.00", "4.00", "2.00")) {
            createProduct("Widget " + price, price, "ACTIVE", category);
        }
        createProduct("Hidden draft", "2.50", "DRAFT", category);

        JsonNode page = api.get("/api/v1/products?categoryId=" + category + "&sort=price,asc&size=2&page=1", null)
                .assertStatus(200).json();
        assertThat(page.get("content").findValuesAsString("name")).containsExactly("Widget 3.00", "Widget 4.00");
        assertThat(page.get("page").get("totalElements").asLong()).isEqualTo(5);
        assertThat(page.get("page").get("totalPages").asInt()).isEqualTo(3);

        JsonNode filtered = api.get("/api/v1/products?categoryId=" + category + "&minPrice=2&maxPrice=4&sort=price,desc",
                null).assertStatus(200).json();
        assertThat(filtered.get("content").findValuesAsString("name"))
                .containsExactly("Widget 4.00", "Widget 3.00", "Widget 2.00");

        JsonNode admin = api.get("/api/v1/products?categoryId=" + category + "&status=DRAFT", ADMIN)
                .assertStatus(200).json();
        assertThat(admin.get("content").findValuesAsString("name")).containsExactly("Hidden draft");

        JsonNode search = api.get("/api/v1/products?categoryId=" + category + "&q=WIDGET%203", null).json();
        assertThat(search.get("content").findValuesAsString("name")).containsExactly("Widget 3.00");
        assertThat(api.get("/api/v1/products?categoryId=" + category + "&q=%25", null).json()
                .get("content").size()).as("LIKE wildcards are literal").isZero();

        api.get("/api/v1/products?size=101", null).assertStatus(400);
        api.get("/api/v1/products?size=0", null).assertStatus(400);
        api.get("/api/v1/products?sort=description", null).assertStatus(400);
        api.get("/api/v1/products?sort=price,sideways", null).assertStatus(400);
        api.get("/api/v1/products?page=-1", null).assertStatus(400);
        api.get("/api/v1/products?minPrice=5&maxPrice=1", null).assertStatus(400);
    }

    @Test
    void updatesRequireTheCurrentEtag() {
        Api.Response created = createProduct("Lamp", "20.00", "DRAFT", null);
        String path = "/api/v1/products/" + created.json().get("id").asString();
        String etag = created.header("ETag");
        String replacement = """
                {"name":"Desk Lamp","description":null,"price":25,"currency":"EUR","categoryId":null,"status":"ACTIVE"}""";

        api.put(path, ADMIN, replacement, null).assertStatus(428);
        api.put(path, ADMIN, replacement, "\"999\"").assertStatus(412);
        Api.Response updated = api.put(path, ADMIN, replacement, etag).assertStatus(200);
        assertThat(updated.json().get("name").asString()).isEqualTo("Desk Lamp");
        assertThat(updated.json().get("description").isNull()).isTrue();
        assertThat(updated.header("ETag")).isNotEqualTo(etag);
        api.put(path, ADMIN, replacement, etag).assertStatus(412);

        Api.Response patched = api.patch(path, ADMIN, "{\"price\":19.99,\"description\":\"Warm light\"}",
                updated.header("ETag")).assertStatus(200);
        assertThat(patched.json().get("price").decimalValue()).isEqualByComparingTo("19.99");
        assertThat(patched.json().get("name").asString()).as("absent fields are kept").isEqualTo("Desk Lamp");
        assertThat(patched.json().get("description").asString()).isEqualTo("Warm light");

        api.patch(path, ADMIN, "{\"sku\":\"OTHER-1\"}", patched.header("ETag")).assertStatus(400);
        api.patch(path, ADMIN, "{\"price\":\"cheap\"}", patched.header("ETag")).assertStatus(400);
        Api.Response invalid = api.patch(path, ADMIN, "{\"name\":null}", patched.header("ETag")).assertStatus(400);
        assertThat(invalid.json().get("errors").findValuesAsString("field")).containsExactly("name");
        api.patch(path, ADMIN, "{\"status\":\"ARCHIVED\"}", patched.header("ETag")).assertStatus(400);
        api.patch(path, ADMIN, "{\"price\":1}", null).assertStatus(428);
    }

    @Test
    void archivingIsIdempotentAndFinal() {
        Api.Response created = createProduct("Chair", "40.00", "ACTIVE", null);
        String path = "/api/v1/products/" + created.json().get("id").asString();

        api.delete(path, ADMIN, "\"999\"").assertStatus(412);
        Api.Response archived = api.delete(path, ADMIN, null).assertStatus(204);
        api.delete(path, ADMIN, null).assertStatus(204);

        api.get(path, null).assertStatus(404);
        assertThat(api.get(path, ADMIN).json().get("status").asString()).isEqualTo("ARCHIVED");
        api.patch(path, ADMIN, "{\"price\":1}", archived.header("ETag")).assertStatus(409);
        api.delete("/api/v1/products/0193a1b2-7c4d-7e8f-9a0b-1c2d3e4f5a6b", ADMIN, null).assertStatus(404);
    }

    @Test
    void concurrentUpdatesWithTheSameEtagLetExactlyOneWin() throws Exception {
        Api.Response created = createProduct("Contended", "10.00", "ACTIVE", null);
        String path = "/api/v1/products/" + created.json().get("id").asString();
        String etag = created.header("ETag");
        int writers = 8;
        ExecutorService pool = Executors.newFixedThreadPool(writers);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Integer>> results = new ArrayList<>();
            for (int i = 0; i < writers; i++) {
                String price = "1" + i + ".00";
                results.add(pool.submit(() -> {
                    start.await();
                    return api.patch(path, ADMIN, "{\"price\":" + price + "}", etag).status();
                }));
            }
            start.countDown();
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> result : results) {
                statuses.add(result.get());
            }
            assertThat(statuses).containsOnly(200, 412);
            assertThat(statuses.stream().filter(s -> s == 200).count()).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
        assertThat(api.get(path, ADMIN).json().get("version").asLong()).isEqualTo(
                created.json().get("version").asLong() + 1);
    }

    @Test
    void categoriesAreListedAndUniqueIgnoringCase() {
        String name = "Kitchen " + uniqueSku();
        api.post("/api/v1/categories", ADMIN, "{\"name\":\"" + name + "\"}").assertStatus(201);
        api.post("/api/v1/categories", ADMIN, "{\"name\":\"" + name.toUpperCase() + "\"}").assertStatus(409);
        assertThat(api.get("/api/v1/categories", null).assertStatus(200).json().findValuesAsString("name"))
                .contains(name);
    }
}
