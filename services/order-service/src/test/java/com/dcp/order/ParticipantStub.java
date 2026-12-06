package com.dcp.order;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Stands in for Inventory's {@code GET /internal/v1/reservations} and Payment's
 * {@code GET /internal/v1/payments} status queries (§6.8.2 step 3). Tests set the snapshot JSON per
 * order; an order without one, or a participant switched to "down", answers 503 (C2). Each request
 * must carry the bearer token the token stub issued.
 */
public final class ParticipantStub {

    private static ParticipantStub shared;

    private final HttpServer server;
    private final Map<UUID, String> reservations = new ConcurrentHashMap<>();
    private final Map<UUID, String> payments = new ConcurrentHashMap<>();
    public final Map<String, Boolean> down = new ConcurrentHashMap<>();
    public final AtomicInteger queries = new AtomicInteger();

    private ParticipantStub() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/reservations", exchange -> answer(exchange, "INVENTORY", reservations));
        server.createContext("/internal/v1/payments", exchange -> answer(exchange, "PAYMENT", payments));
        server.start();
    }

    public static synchronized ParticipantStub shared() throws IOException {
        if (shared == null) {
            shared = new ParticipantStub();
        }
        return shared;
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public void inventory(UUID orderId, String snapshotJson) {
        reservations.put(orderId, snapshotJson);
    }

    public void payment(UUID orderId, String snapshotJson) {
        payments.put(orderId, snapshotJson);
    }

    public void forget(UUID orderId) {
        reservations.remove(orderId);
        payments.remove(orderId);
    }

    private void answer(HttpExchange exchange, String participant, Map<UUID, String> snapshots) throws IOException {
        try (exchange) {
            queries.incrementAndGet();
            String authorization = exchange.getRequestHeaders().getFirst("Authorization");
            if (authorization == null || !authorization.startsWith("Bearer ")) {
                exchange.sendResponseHeaders(401, -1);
                return;
            }
            String query = exchange.getRequestURI().getQuery();
            UUID orderId = query != null && query.startsWith("orderId=") ? UUID.fromString(query.substring(8)) : null;
            String body = orderId == null ? null : snapshots.get(orderId);
            if (body == null || Boolean.TRUE.equals(down.get(participant))) {
                exchange.sendResponseHeaders(503, -1);
                return;
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }
    }
}
