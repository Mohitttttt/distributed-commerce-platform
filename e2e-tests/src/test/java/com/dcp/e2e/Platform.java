package com.dcp.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The system as a client sees it: every call goes through the gateway (PROJECT_SPEC.md §14, E2E
 * row). Configuration:
 *
 * <ul>
 *   <li>{@code e2e.gateway} (system property) or {@code E2E_GATEWAY}: gateway base URL, default
 *       {@code http://localhost:8080};</li>
 *   <li>{@code E2E_ADMIN_EMAIL} / {@code E2E_ADMIN_PASSWORD}: Identity's bootstrap administrator.</li>
 * </ul>
 *
 * Logins happen once per JVM: the gateway allows a burst of 10 auth requests, then one per 5 s.
 */
final class Platform {

    static final Set<String> FINAL = Set.of("CONFIRMED", "REJECTED", "CANCELLED", "REFUNDED");
    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicReference<Platform> INSTANCE = new AtomicReference<>();

    final String gateway;
    final String adminToken;
    final String customerToken;

    private Platform(String gateway) {
        this.gateway = gateway;
        this.adminToken = login(required("E2E_ADMIN_EMAIL"), required("E2E_ADMIN_PASSWORD"));
        String email = "e2e-" + UUID.randomUUID().toString().substring(0, 8) + "@dcp.local";
        String password = "E2e-" + UUID.randomUUID();
        Response registered = post("/api/v1/auth/register", null, Map.of("email", email, "password", password), null);
        assertThat(registered.status()).as("register: %s", registered.body()).isIn(200, 201, 202);
        this.customerToken = login(email, password);
    }

    static Platform get() {
        return INSTANCE.updateAndGet(existing -> existing != null ? existing : new Platform(setting("e2e.gateway",
                "E2E_GATEWAY", "http://localhost:8080")));
    }

    // ---- catalog and stock ------------------------------------------------------------------

    record Product(UUID id, String sku) {
    }

    /** An active product with {@code stock} units on hand, visible to Inventory. */
    Product product(String price, int stock) {
        String sku = "E2E-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        Response created = post("/api/v1/products", adminToken, Map.of("sku", sku, "name", "E2E " + sku, "price",
                price, "currency", "EUR", "status", "ACTIVE"), UUID.randomUUID().toString());
        assertThat(created.status()).as("create product: %s", created.body()).isEqualTo(201);
        Product product = new Product(UUID.fromString(created.json().path("id").asString()), sku);
        if (stock > 0) {
            // ProductCreated reaches Inventory asynchronously, through the outbox and the broker.
            await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofSeconds(1)).until(() -> {
                Response restock = post("/api/v1/inventory/" + sku + "/adjustments", adminToken,
                        Map.of("type", "RESTOCK", "quantityDelta", stock, "reason", "e2e stock"),
                        UUID.randomUUID().toString());
                if (restock.status() == 404) {
                    return false;
                }
                assertThat(restock.status()).as("restock: %s", restock.body()).isIn(200, 201);
                return true;
            });
        }
        return product;
    }

    JsonNode stock(String sku) {
        Response response = get("/api/v1/inventory/" + sku, adminToken);
        assertThat(response.status()).as("stock: %s", response.body()).isEqualTo(200);
        return response.json();
    }

    // ---- orders -----------------------------------------------------------------------------

    Response placeOrder(Product product, int quantity, String idempotencyKey) {
        return post("/api/v1/orders", customerToken, Map.of("lines", List.of(Map.of("productId",
                product.id().toString(), "quantity", quantity))), idempotencyKey);
    }

    UUID placeOrder(Product product, int quantity) {
        Response response = placeOrder(product, quantity, UUID.randomUUID().toString());
        assertThat(response.status()).as("place order: %s", response.body()).isEqualTo(202);
        return UUID.fromString(response.json().path("id").asString());
    }

    JsonNode order(UUID orderId) {
        Response response = get("/api/v1/orders/" + orderId, customerToken);
        assertThat(response.status()).as("order: %s", response.body()).isEqualTo(200);
        return response.json();
    }

    /** Waits until the order reaches one of {@code statuses}, failing fast on another final state. */
    JsonNode awaitStatus(UUID orderId, Duration timeout, String... statuses) {
        Set<String> wanted = Set.of(statuses);
        AtomicReference<JsonNode> last = new AtomicReference<>();
        await().atMost(timeout).pollInterval(Duration.ofMillis(500)).until(() -> {
            JsonNode order = order(orderId);
            last.set(order);
            String status = order.path("status").asString();
            if (!wanted.contains(status) && FINAL.contains(status)) {
                throw new AssertionError("order " + orderId + " ended " + status + ", expected " + wanted + ": "
                        + order);
            }
            return wanted.contains(status);
        });
        return last.get();
    }

    Response cancel(UUID orderId) {
        return post("/api/v1/orders/" + orderId + "/cancel", customerToken, Map.of(), null);
    }

    Response adminRefund(UUID orderId) {
        return post("/api/v1/admin/orders/" + orderId + "/refund", adminToken, Map.of(),
                UUID.randomUUID().toString());
    }

    /** Payment's admin view of the order's payment ({@code payment} is null when none exists). */
    JsonNode payment(UUID orderId) {
        Response response = get("/api/v1/payments?orderId=" + orderId, adminToken);
        assertThat(response.status()).as("payment: %s", response.body()).isEqualTo(200);
        return response.json();
    }

    /** The node's text, or {@code fallback} when it is missing or JSON null. */
    static String text(JsonNode node, String fallback) {
        return node == null || node.isMissingNode() || node.isNull() ? fallback : node.asString();
    }

    static BigDecimal amount(JsonNode node) {
        return new BigDecimal(node.asString());
    }

    // ---- HTTP -------------------------------------------------------------------------------

    record Response(int status, String body) {

        JsonNode json() {
            return body == null || body.isBlank() ? JSON.createObjectNode() : JSON.readTree(body);
        }
    }

    Response get(String path, String token) {
        return send("GET", path, token, null, null);
    }

    Response post(String path, String token, Object body, String idempotencyKey) {
        return send("POST", path, token, JSON.writeValueAsString(body), idempotencyKey);
    }

    private Response send(String method, String path, String token, String body, String idempotencyKey) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(gateway + path))
                .timeout(Duration.ofSeconds(30))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body));
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        if (idempotencyKey != null) {
            request.header("Idempotency-Key", idempotencyKey);
        }
        try {
            HttpResponse<String> response = CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofString());
            return new Response(response.statusCode(), response.body());
        } catch (IOException e) {
            throw new UncheckedIOException(method + " " + path, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private String login(String email, String password) {
        Response response = post("/api/v1/auth/login", null, Map.of("email", email, "password", password), null);
        assertThat(response.status()).as("login %s: %s", email, response.body()).isEqualTo(200);
        return response.json().path("accessToken").asString();
    }

    static String setting(String property, String env, String fallback) {
        String value = System.getProperty(property);
        if (value == null || value.isBlank()) {
            value = System.getenv(env);
        }
        return value == null || value.isBlank() ? fallback : value;
    }

    private static String required(String env) {
        String value = System.getenv(env);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(env + " must be set (Identity's bootstrap administrator)");
        }
        return value;
    }
}
