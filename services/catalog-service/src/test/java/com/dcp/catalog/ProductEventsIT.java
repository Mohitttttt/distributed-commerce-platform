package com.dcp.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.dcp.messaging.broker.RabbitMqBroker;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.GetResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Product events through the transactional outbox and the real broker (§4.3, §7.3): every write
 * queues its event in the same transaction, the relay publishes it as {@code catalog-service}, and
 * Inventory's queue receives {@code ProductCreated}.
 */
class ProductEventsIT extends CatalogIntegrationTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void eachWriteQueuesItsEventInOrderAndTheRelayPublishesThem() throws Exception {
        Api.Response created = createProduct("Evented clock", "50.00", "DRAFT", null);
        String id = created.json().get("id").asString();
        Api.Response updated = api.patch("/api/v1/products/" + id, ADMIN, "{\"status\":\"ACTIVE\"}",
                created.header("ETag")).assertStatus(200);
        api.delete("/api/v1/products/" + id, ADMIN, updated.header("ETag")).assertStatus(204);
        api.delete("/api/v1/products/" + id, ADMIN, null).assertStatus(204);

        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT message_type, routing_key, exchange, (payload -> 'payload' ->> 'version')::bigint AS version
                FROM outbox_message WHERE aggregate_type = 'Product' AND aggregate_id = ? ORDER BY seq""", id);
        assertThat(rows).extracting(r -> r.get("message_type"))
                .containsExactly("ProductCreated", "ProductUpdated", "ProductArchived");
        assertThat(rows).extracting(r -> r.get("routing_key"))
                .containsExactly("catalog.product-created", "catalog.product-updated", "catalog.product-archived");
        assertThat(rows).extracting(r -> r.get("exchange")).containsOnly("commerce.events");
        assertThat(rows).extracting(r -> ((Number) r.get("version")).longValue()).isSorted();

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM outbox_message WHERE aggregate_id = ? AND published_at IS NOT NULL",
                Integer.class, id)).isEqualTo(3));
        // No service subscribes to updates/archives yet: recorded as published, not retried (ADR-0005).
        assertThat(jdbc.queryForList("SELECT last_error FROM outbox_message WHERE aggregate_id = ? "
                + "AND message_type <> 'ProductCreated'", String.class, id))
                .containsOnly("unroutable: no subscriber bound");

        JsonNode envelope = awaitDelivery(id);
        assertThat(envelope.get("messageType").asString()).isEqualTo("ProductCreated");
        assertThat(envelope.get("producer").asString()).isEqualTo("catalog-service");
        assertThat(envelope.get("aggregateId").asString()).isEqualTo(id);
        assertThat(envelope.get("payload").get("sku").asString()).isEqualTo(created.json().get("sku").asString());
        assertThat(envelope.get("payload").get("status").asString()).isEqualTo("DRAFT");
    }

    @Test
    void aRejectedWriteQueuesNoEvent() {
        Api.Response created = createProduct("Unique", "1.00", "ACTIVE", null);
        String sku = created.json().get("sku").asString();
        int before = jdbc.queryForObject("SELECT count(*) FROM outbox_message", Integer.class);

        api.post("/api/v1/products", ADMIN, productJson(sku, "Clash", "1.00", null, null)).assertStatus(409);
        api.patch("/api/v1/products/" + created.json().get("id").asString(), ADMIN, "{\"price\":2}", "\"999\"")
                .assertStatus(412);

        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_message", Integer.class)).isEqualTo(before);
    }

    /** Reads Inventory's queue as inventory-service until this product's event arrives. */
    private static JsonNode awaitDelivery(String productId) throws Exception {
        RabbitMqBroker broker = RabbitMqBroker.shared();
        AtomicReference<JsonNode> found = new AtomicReference<>();
        try (Connection connection = broker.connect("inventory-service"); Channel channel = connection.createChannel()) {
            await().atMost(Duration.ofSeconds(30)).until(() -> {
                GetResponse response;
                while ((response = channel.basicGet("inventory.events.q", true)) != null) {
                    JsonNode envelope = JSON.readTree(new String(response.getBody(), StandardCharsets.UTF_8));
                    if (productId.equals(envelope.get("aggregateId").asString())) {
                        found.set(envelope);
                    }
                }
                return found.get() != null;
            });
        }
        return found.get();
    }
}
