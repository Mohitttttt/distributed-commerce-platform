package com.dcp.order;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Stands in for Identity's token endpoint and Catalog's internal batch endpoint. It checks that the
 * batch request carries the bearer token Identity issued, can be switched to 503 (F18), and counts
 * batch calls.
 */
public final class CatalogStub {

    private static final String TOKEN = "stub-service-token";
    private static CatalogStub shared;

    private final HttpServer server;
    private final Map<UUID, Product> products = new ConcurrentHashMap<>();
    public final AtomicBoolean down = new AtomicBoolean();
    public final AtomicInteger batchCalls = new AtomicInteger();

    public record Product(UUID id, String sku, String name, BigDecimal price, String currency, String status) {
    }

    private CatalogStub() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/oauth2/token", this::token);
        server.createContext("/internal/v1/products:batch", this::batch);
        server.start();
    }

    public static synchronized CatalogStub shared() throws IOException {
        if (shared == null) {
            shared = new CatalogStub();
        }
        return shared;
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public Product add(String sku, String price) {
        return add(sku, price, "USD", "ACTIVE");
    }

    public Product add(String sku, String price, String currency, String status) {
        Product product = new Product(UUID.randomUUID(), sku, "Product " + sku, new BigDecimal(price), currency, status);
        products.put(product.id(), product);
        return product;
    }

    private void token(HttpExchange exchange) throws IOException {
        respond(exchange, 200, "{\"access_token\":\"" + TOKEN + "\",\"token_type\":\"Bearer\",\"expires_in\":900,"
                + "\"scope\":\"catalog.products.read\"}");
    }

    private void batch(HttpExchange exchange) throws IOException {
        batchCalls.incrementAndGet();
        if (down.get()) {
            respond(exchange, 503, "{}");
            return;
        }
        if (!("Bearer " + TOKEN).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
            respond(exchange, 401, "{}");
            return;
        }
        String query = URLDecoder.decode(exchange.getRequestURI().getRawQuery(), StandardCharsets.UTF_8);
        List<String> found = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        for (String id : Arrays.stream(query.substring(query.indexOf('=') + 1).split(",")).toList()) {
            Product p = products.get(UUID.fromString(id));
            if (p == null) {
                missing.add("\"" + id + "\"");
            } else {
                found.add("{\"id\":\"%s\",\"sku\":\"%s\",\"name\":\"%s\",\"price\":%s,\"currency\":\"%s\",\"status\":\"%s\",\"version\":0}"
                        .formatted(p.id(), p.sku(), p.name(), p.price().toPlainString(), p.currency(), p.status()));
            }
        }
        respond(exchange, 200, "{\"products\":[" + String.join(",", found) + "],\"missing\":["
                + String.join(",", missing) + "]}");
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
