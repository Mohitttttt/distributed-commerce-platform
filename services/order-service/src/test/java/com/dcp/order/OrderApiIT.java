package com.dcp.order;

import static org.assertj.core.api.Assertions.assertThat;

import com.dcp.order.Api.Response;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The customer order API (§4.5): Idempotency-Key semantics (R3), the Catalog snapshot and its
 * outage (F18), validation, ownership (others get 404) and customer cancel (F3).
 */
class OrderApiIT extends AbstractOrderIT {

    private Api api;

    @BeforeEach
    void client() {
        api = new Api("http://localhost:" + port);
        catalog.down.set(false);
    }

    private static String body(UUID productId, int quantity) {
        return "{\"lines\":[{\"productId\":\"" + productId + "\",\"quantity\":" + quantity + "}]}";
    }

    private Response create(String token, String key, String json) {
        return api.post("/api/v1/orders", token, json, "Idempotency-Key", key);
    }

    @Test
    void anOrderIsAcceptedWithTheCatalogSnapshotAndFencesItsParticipants() {
        UUID customer = UUID.randomUUID();
        var product = catalog.add(uniqueSku(), "12.50");

        Response created = create(TOKENS.customer(customer.toString()), UUID.randomUUID().toString(),
                body(product.id(), 3)).assertStatus(202);

        UUID orderId = UUID.fromString(created.json().path("id").asString());
        assertThat(created.header("Location")).isEqualTo("/api/v1/orders/" + orderId);
        assertThat(created.header("Idempotent-Replayed")).isEqualTo("false");
        assertThat(created.json().path("status").asString()).isEqualTo("PENDING");
        assertThat(created.json().path("totalAmount").decimalValue()).isEqualByComparingTo("37.50");
        assertThat(created.json().path("currency").asString()).isEqualTo("USD");
        assertThat(created.json().path("lines").get(0).path("sku").asString()).isEqualTo(product.sku());
        assertThat(commands(orderId)).containsExactly("FenceOrder@1", "FenceOrder@1");
    }

    @Test
    void theSameKeyAndBodyReplaysTheFirstResponseWithoutASecondOrderOrCatalogCall() {
        String token = TOKENS.customer(UUID.randomUUID().toString());
        String key = UUID.randomUUID().toString();
        String json = body(catalog.add(uniqueSku(), "5.00").id(), 1);
        Response first = create(token, key, json).assertStatus(202);
        int calls = catalog.batchCalls.get();

        Response again = create(token, key, json).assertStatus(202);

        assertThat(again.header("Idempotent-Replayed")).isEqualTo("true");
        assertThat(again.body()).isEqualTo(first.body());
        assertThat(catalog.batchCalls.get()).isEqualTo(calls);
        UUID orderId = UUID.fromString(first.json().path("id").asString());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM orders WHERE customer_id = (SELECT customer_id "
                + "FROM orders WHERE id = ?)", Integer.class, orderId)).isEqualTo(1);
    }

    @Test
    void concurrentRequestsWithOneKeyCreateExactlyOneOrder() throws Exception {
        UUID customer = UUID.randomUUID();
        String token = TOKENS.customer(customer.toString());
        String key = UUID.randomUUID().toString();
        String json = body(catalog.add(uniqueSku(), "5.00").id(), 1);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Response>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < 8; i++) {
                Callable<Response> call = () -> {
                    start.await();
                    return create(token, key, json);
                };
                futures.add(pool.submit(call));
            }
            start.countDown();
            List<String> ids = new ArrayList<>();
            for (Future<Response> future : futures) {
                Response response = future.get();
                assertThat(response.status()).isEqualTo(202);
                ids.add(response.json().path("id").asString());
            }
            assertThat(ids).containsOnly(ids.getFirst());
        } finally {
            pool.shutdownNow();
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM orders WHERE customer_id = ?", Integer.class, customer))
                .isEqualTo(1);
    }

    @Test
    void reusingAKeyForADifferentRequestIsRejected() {
        String token = TOKENS.customer(UUID.randomUUID().toString());
        String key = UUID.randomUUID().toString();
        var product = catalog.add(uniqueSku(), "5.00");
        create(token, key, body(product.id(), 1)).assertStatus(202);

        Response reused = create(token, key, body(product.id(), 2)).assertStatus(422);
        assertThat(reused.json().path("type").asString()).endsWith("idempotency-key-reused");

        // Keys are scoped per user: another customer may use the same key.
        create(TOKENS.customer(UUID.randomUUID().toString()), key, body(product.id(), 2)).assertStatus(202);
    }

    @Test
    void aCatalogOutageCreatesNothingAndLeavesTheKeyRetryable() {
        UUID customer = UUID.randomUUID();
        String token = TOKENS.customer(customer.toString());
        String key = UUID.randomUUID().toString();
        String json = body(catalog.add(uniqueSku(), "5.00").id(), 1);
        catalog.down.set(true);

        Response unavailable = create(token, key, json).assertStatus(503);
        assertThat(unavailable.header("Retry-After")).isEqualTo("5");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM orders WHERE customer_id = ?", Integer.class, customer))
                .isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM idempotency_record WHERE user_id = ?", Integer.class,
                customer.toString())).isZero();

        catalog.down.set(false);
        create(token, key, json).assertStatus(202);
    }

    @Test
    void invalidRequestsAreRejectedBeforeAnyCatalogCall() {
        String token = TOKENS.customer(UUID.randomUUID().toString());
        UUID product = catalog.add(uniqueSku(), "5.00").id();
        int calls = catalog.batchCalls.get();

        api.post("/api/v1/orders", token, body(product, 1)).assertStatus(400);
        create(token, "not-a-uuid", body(product, 1)).assertStatus(400);
        create(token, UUID.randomUUID().toString(), body(product, 0)).assertStatus(400);
        create(token, UUID.randomUUID().toString(), body(product, 101)).assertStatus(400);
        create(token, UUID.randomUUID().toString(), "{\"lines\":[]}").assertStatus(400);
        create(token, UUID.randomUUID().toString(), "{\"lines\":[{\"productId\":\"" + product + "\",\"quantity\":1},"
                + "{\"productId\":\"" + product + "\",\"quantity\":2}]}").assertStatus(400);
        assertThat(catalog.batchCalls.get()).isEqualTo(calls);
    }

    @Test
    void unavailableOrMixedCurrencyProductsAreUnprocessable() {
        String token = TOKENS.customer(UUID.randomUUID().toString());
        create(token, UUID.randomUUID().toString(), body(UUID.randomUUID(), 1)).assertStatus(422);
        create(token, UUID.randomUUID().toString(),
                body(catalog.add(uniqueSku(), "5.00", "USD", "ARCHIVED").id(), 1)).assertStatus(422);
        UUID usd = catalog.add(uniqueSku(), "5.00").id();
        UUID eur = catalog.add(uniqueSku(), "5.00", "EUR", "ACTIVE").id();
        create(token, UUID.randomUUID().toString(), "{\"lines\":[{\"productId\":\"" + usd + "\",\"quantity\":1},"
                + "{\"productId\":\"" + eur + "\",\"quantity\":1}]}").assertStatus(422);
    }

    @Test
    void ordersAreVisibleOnlyToTheirOwnerAndAdministrators() {
        UUID owner = UUID.randomUUID();
        String ownerToken = TOKENS.customer(owner.toString());
        UUID orderId = UUID.fromString(create(ownerToken, UUID.randomUUID().toString(),
                body(catalog.add(uniqueSku(), "5.00").id(), 1)).assertStatus(202).json().path("id").asString());

        Response mine = api.get("/api/v1/orders/" + orderId, ownerToken).assertStatus(200);
        assertThat(mine.json().path("saga").path("type").asString()).isEqualTo("PLACEMENT");
        assertThat(mine.json().path("reconciliationRequired").asBoolean()).isFalse();
        String stranger = TOKENS.customer(UUID.randomUUID().toString());
        api.get("/api/v1/orders/" + orderId, stranger).assertStatus(404);
        api.post("/api/v1/orders/" + orderId + "/cancel", stranger, "").assertStatus(404);
        api.get("/api/v1/orders/" + orderId, TOKENS.admin(UUID.randomUUID().toString())).assertStatus(200);
        api.get("/api/v1/orders/" + orderId, null).assertStatus(401);

        Response list = api.get("/api/v1/orders?size=5", ownerToken).assertStatus(200);
        assertThat(list.json().path("totalElements").asLong()).isEqualTo(1);
        assertThat(list.json().path("content").get(0).path("id").asString()).isEqualTo(orderId.toString());
        assertThat(api.get("/api/v1/orders", stranger).assertStatus(200).json().path("totalElements").asLong())
                .isZero();
        api.get("/api/v1/orders?size=101", ownerToken).assertStatus(400);
    }

    @Test
    void aCustomerCanCancelBeforeAuthorizationAndIsRefusedAfter() {
        UUID owner = UUID.randomUUID();
        String token = TOKENS.customer(owner.toString());
        UUID orderId = UUID.fromString(create(token, UUID.randomUUID().toString(),
                body(catalog.add(uniqueSku(), "5.00").id(), 1)).assertStatus(202).json().path("id").asString());
        new Participants(orderId).fenced().reserved();

        Response cancelled = api.post("/api/v1/orders/" + orderId + "/cancel", token, "").assertStatus(202);
        assertThat(cancelled.json().path("status").asString()).isEqualTo("CANCELLING");
        api.post("/api/v1/orders/" + orderId + "/cancel", token, "").assertStatus(202);

        UUID authorized = UUID.fromString(create(token, UUID.randomUUID().toString(),
                body(catalog.add(uniqueSku(), "5.00").id(), 1)).assertStatus(202).json().path("id").asString());
        new Participants(authorized).fenced().reserved().authorized();
        api.post("/api/v1/orders/" + authorized + "/cancel", token, "").assertStatus(409);
    }

    @Test
    void serviceTokensCannotUseTheCustomerApi() {
        String service = TOKENS.service("catalog-service", "order-service", "orders.read");
        api.get("/api/v1/orders", service).assertStatus(403);
    }
}
