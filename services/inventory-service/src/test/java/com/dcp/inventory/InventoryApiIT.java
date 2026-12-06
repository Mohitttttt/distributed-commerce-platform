package com.dcp.inventory;

import static org.assertj.core.api.Assertions.assertThat;

import com.dcp.events.inventory.InventoryMessages.Line;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * ADMIN stock endpoints with idempotent adjustments (§4.4, §8.1) and the reservation status query
 * for Order reconciliation (§6.8), with their authorization (§9).
 */
class InventoryApiIT extends AbstractInventoryIT {

    private static final String ADMIN = TOKENS.admin("admin-1");
    private static final String OTHER_ADMIN = TOKENS.admin("admin-2");
    private static final String CUSTOMER = TOKENS.customer("customer-1");
    private static final String ORDER_SERVICE = TOKENS.service("order-service", "inventory-service",
            "inventory.reservations.read");

    private Api api;

    @BeforeEach
    void client() {
        api = new Api("http://localhost:" + port);
    }

    @Test
    void adminsReadStock() {
        String sku = stock(7);
        Api.Response response = api.get("/api/v1/inventory/" + sku, ADMIN).assertStatus(200);
        assertThat(response.json().get("onHand").asInt()).isEqualTo(7);
        assertThat(response.json().get("available").asInt()).isEqualTo(7);

        assertThat(api.get("/api/v1/inventory/NO-SUCH-SKU", ADMIN).status()).isEqualTo(404);
        assertThat(api.get("/api/v1/inventory/" + sku, CUSTOMER).status()).isEqualTo(403);
        assertThat(api.get("/api/v1/inventory/" + sku, null).status()).isEqualTo(401);
        assertThat(api.get("/api/v1/inventory/" + sku, ORDER_SERVICE).status()).isEqualTo(403);
    }

    @Test
    void anAdjustmentIsAppliedOncePerIdempotencyKey() {
        String sku = stock(5);
        String key = UUID.randomUUID().toString();
        String body = adjustment("RESTOCK", 10, "delivery 42");

        Api.Response first = adjust(sku, ADMIN, body, key).assertStatus(200);
        assertThat(first.json().get("onHand").asInt()).isEqualTo(15);
        assertThat(first.header("Idempotent-Replayed")).isEqualTo("false");

        Api.Response replay = adjust(sku, ADMIN, body, key).assertStatus(200);
        assertThat(replay.body()).isEqualTo(first.body());
        assertThat(replay.header("Idempotent-Replayed")).isEqualTo("true");
        assertThat(onHand(sku)).isEqualTo(15);

        assertThat(adjust(sku, ADMIN, adjustment("RESTOCK", 11, "delivery 42"), key).status())
                .as("same key, different request").isEqualTo(422);
        assertThat(adjust(sku, OTHER_ADMIN, body, key).status()).as("keys are per user").isEqualTo(200);
        assertThat(onHand(sku)).isEqualTo(25);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM stock_movement WHERE sku = ? AND kind = 'ADJUSTMENT'",
                Integer.class, sku)).isEqualTo(2);
    }

    @Test
    void invalidAdjustmentsAreRefused() {
        String sku = stock(5);
        assertThat(adjust(sku, ADMIN, adjustment("RESTOCK", 1, "x"), null).status()).isEqualTo(400);
        assertThat(adjust(sku, ADMIN, adjustment("RESTOCK", 1, "x"), "not-a-uuid").status()).isEqualTo(400);
        assertThat(adjust(sku, ADMIN, adjustment("RESTOCK", -1, "x"), UUID.randomUUID().toString()).status())
                .isEqualTo(400);
        assertThat(adjust(sku, ADMIN, adjustment("CORRECTION", 0, "x"), UUID.randomUUID().toString()).status())
                .isEqualTo(400);
        assertThat(adjust("NO-SUCH-SKU", ADMIN, adjustment("RESTOCK", 1, "x"), UUID.randomUUID().toString()).status())
                .isEqualTo(404);
        assertThat(adjust(sku, CUSTOMER, adjustment("RESTOCK", 1, "x"), UUID.randomUUID().toString()).status())
                .isEqualTo(403);
        assertThat(onHand(sku)).isEqualTo(5);
    }

    @Test
    void aCorrectionCannotTakeReservedStock() {
        String sku = stock(5);
        placement().reserve(leaseInSeconds(600), new Line(sku, 4));
        String key = UUID.randomUUID().toString();

        Api.Response refused = adjust(sku, ADMIN, adjustment("CORRECTION", -2, "shrinkage"), key);
        assertThat(refused.status()).isEqualTo(409);
        assertThat(refused.body()).contains("insufficient-unreserved-stock");
        assertThat(adjust(sku, ADMIN, adjustment("CORRECTION", -1, "shrinkage"), key).status())
                .as("a failed request leaves the key usable").isEqualTo(200);
        assertThat(onHand(sku)).isEqualTo(4);
        assertThat(reserved(sku)).isEqualTo(4);
    }

    @Test
    void theReservationStatusQueryNeedsTheServiceScope() {
        String sku = stock(5);
        Saga saga = placement();
        saga.reserve(leaseInSeconds(600), new Line(sku, 2));
        String path = "/internal/v1/reservations?orderId=" + saga.orderId;

        Api.Response response = api.get(path, ORDER_SERVICE).assertStatus(200);
        assertThat(response.json().get("acceptedGeneration").asLong()).isEqualTo(1);
        assertThat(response.json().get("reservation").get("status").asString()).isEqualTo("RESERVED");
        assertThat(response.json().get("receipts").get(0).get("operationKey").asString())
                .isEqualTo("reserve-" + saga.orderId);

        Api.Response unknown = api.get("/internal/v1/reservations?orderId=" + UUID.randomUUID(), ORDER_SERVICE)
                .assertStatus(200);
        assertThat(unknown.json().get("acceptedGeneration").asLong()).isZero();
        assertThat(unknown.json().get("reservation").isNull()).isTrue();

        assertThat(api.get(path, ADMIN).status()).isEqualTo(403);
        assertThat(api.get(path, TOKENS.service("order-service", "inventory-service", "catalog.products.read"))
                .status()).isEqualTo(403);
        assertThat(api.get(path, TOKENS.service("order-service", "catalog-service", "inventory.reservations.read"))
                .status()).as("token minted for another service").isEqualTo(401);
        assertThat(api.get(path, null).status()).isEqualTo(401);
    }

    private Api.Response adjust(String sku, String token, String body, String key) {
        return api.post("/api/v1/inventory/" + sku + "/adjustments", token, body, "Idempotency-Key", key);
    }

    private static String adjustment(String type, int delta, String reason) {
        return "{\"type\":\"%s\",\"quantityDelta\":%d,\"reason\":\"%s\"}".formatted(type, delta, reason);
    }
}
