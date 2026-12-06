package com.dcp.order.order;

import com.dcp.order.config.OrderProperties;
import com.dcp.order.order.CatalogClient.ProductSnapshot;
import com.dcp.order.saga.SagaEngine;
import com.dcp.order.saga.SagaEngine.CancelOutcome;
import com.dcp.order.saga.SagaRepository;
import com.dcp.order.saga.SagaRepository.LineRow;
import com.dcp.order.saga.SagaRepository.OrderRow;
import com.dcp.order.saga.SagaRepository.SagaRow;
import com.dcp.web.error.ApiException;
import com.dcp.web.id.UuidV7;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Order API logic (PROJECT_SPEC.md §4.5, §8.1). Order creation: a read-only idempotency lookup, the
 * Catalog snapshot outside any transaction, then one write transaction that claims the key and
 * persists the order, the generation-1 placement and both {@code FenceOrder} commands.
 */
@Service
public class OrderService {

    static final int MAX_LINES = 50;
    static final int MAX_QUANTITY = 100;
    static final int MAX_PAGE_SIZE = 100;

    private final SagaRepository repository;
    private final SagaEngine engine;
    private final CatalogClient catalog;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final JsonMapper json;
    private final OrderProperties properties;
    private final Clock clock;
    private final MeterRegistry meters;

    public OrderService(SagaRepository repository, SagaEngine engine, CatalogClient catalog, JdbcTemplate jdbc,
                        TransactionTemplate transactions, JsonMapper json, OrderProperties properties, Clock clock,
                        MeterRegistry meters) {
        this.repository = repository;
        this.engine = engine;
        this.catalog = catalog;
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.json = json;
        this.properties = properties;
        this.clock = clock;
        this.meters = meters;
    }

    // ---- requests and views -----------------------------------------------------------------

    public record CreateOrderRequest(List<LineRequest> lines) {
    }

    public record LineRequest(UUID productId, Integer quantity) {
    }

    public record LineView(int lineNo, UUID productId, String sku, String name, BigDecimal unitPrice, int quantity) {
    }

    public record SagaView(UUID id, String type, String status, String currentStep, String trigger, long generation) {
    }

    public record OrderView(UUID id, UUID customerId, String status, BigDecimal totalAmount, String currency,
                            long sagaGeneration, boolean reconciliationRequired, SagaView saga, List<LineView> lines,
                            Instant createdAt, Instant updatedAt, long version) {
    }

    public record OrderPage(List<OrderView> content, int page, int size, long totalElements) {
    }

    /** A response to send, produced now or replayed from the idempotency record. */
    public record StoredResponse(int status, String body, UUID orderId, boolean replayed) {
    }

    // ---- create -----------------------------------------------------------------------------

    public StoredResponse create(UUID customerId, String idempotencyKey, CreateOrderRequest request) {
        UUID key = parseKey(idempotencyKey);
        validate(request);
        String userId = customerId.toString();
        String hash = hash(request);
        Optional<StoredResponse> stored = lookup(userId, key, hash);
        if (stored.isPresent()) {
            return stored.get();
        }
        List<UUID> productIds = request.lines().stream().map(LineRequest::productId).toList();
        CatalogClient.BatchResponse snapshot = catalog.snapshot(productIds);
        List<LineRow> lines = lines(request, snapshot);
        String currency = lines.isEmpty() ? null : currencyOf(snapshot, lines);
        BigDecimal total = lines.stream().map(l -> l.unitPrice().multiply(BigDecimal.valueOf(l.quantity())))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        return transactions.execute(status -> {
            StoredResponse previous = claim(userId, key, hash);
            if (previous != null) {
                return previous;
            }
            UUID orderId = UuidV7.generate(clock);
            repository.insertOrder(orderId, customerId, total, currency);
            lines.forEach(line -> repository.insertLine(orderId, line));
            engine.startPlacement(orderId);
            String body = json.writeValueAsString(view(orderId));
            jdbc.update("UPDATE idempotency_record SET status = 'COMPLETED', response_code = 202, response_body = ? "
                    + "WHERE user_id = ? AND key = ?", body, userId, key);
            meters.counter("orders_created").increment();
            return new StoredResponse(202, body, orderId, false);
        });
    }

    // ---- admin refund (§4.5, §5.2.2, F32) -----------------------------------------------------

    /**
     * {@code POST /api/v1/admin/orders/{id}/refund}: refund succession for a {@code CONFIRMED} order
     * with no active saga. The same key replays the stored response; a different key while a refund
     * is active (or the order is not {@code CONFIRMED}) is 409. The key is claimed in the succession
     * transaction, so concurrent requests produce exactly one {@code REFUND} saga.
     */
    public StoredResponse refund(UUID orderId, UUID adminId, String idempotencyKey) {
        UUID key = parseKey(idempotencyKey);
        String userId = adminId.toString();
        String hash = sha256("refund:" + orderId);
        Optional<StoredResponse> stored = lookup(userId, key, hash);
        if (stored.isPresent()) {
            return stored.get();
        }
        return transactions.execute(status -> {
            StoredResponse previous = claim(userId, key, hash);
            if (previous != null) {
                return previous;
            }
            OrderRow order = repository.lockOrder(orderId).orElseThrow(OrderService::notFound);
            boolean started = engine.startRefund(order, "admin:" + adminId).isPresent();
            int code = started ? 202 : 409;
            String body = json.writeValueAsString(view(orderId));
            jdbc.update("UPDATE idempotency_record SET status = 'COMPLETED', response_code = ?, response_body = ? "
                    + "WHERE user_id = ? AND key = ?", code, body, userId, key);
            meters.counter("order_refund_requests", "outcome", started ? "started" : "conflict").increment();
            return new StoredResponse(code, body, orderId, false);
        });
    }

    private List<LineRow> lines(CreateOrderRequest request, CatalogClient.BatchResponse snapshot) {
        Map<UUID, ProductSnapshot> products = snapshot.products() == null ? Map.of() : snapshot.products().stream()
                .collect(Collectors.toMap(ProductSnapshot::id, Function.identity(), (a, b) -> a));
        List<String> problems = new ArrayList<>();
        List<LineRow> lines = new ArrayList<>();
        int lineNo = 1;
        for (LineRequest line : request.lines()) {
            ProductSnapshot product = products.get(line.productId());
            if (product == null) {
                problems.add(line.productId() + " does not exist");
            } else if (!"ACTIVE".equals(product.status())) {
                problems.add(line.productId() + " is not available (" + product.status() + ")");
            } else {
                lines.add(new LineRow(lineNo++, product.id(), product.sku(), product.name(), product.price(),
                        line.quantity()));
            }
        }
        if (!problems.isEmpty()) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "products-unavailable", "Products unavailable",
                    String.join("; ", problems));
        }
        return lines;
    }

    private static String currencyOf(CatalogClient.BatchResponse snapshot, List<LineRow> lines) {
        Set<String> currencies = snapshot.products().stream()
                .filter(p -> lines.stream().anyMatch(l -> l.productId().equals(p.id())))
                .map(ProductSnapshot::currency).collect(Collectors.toSet());
        if (currencies.size() != 1) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "mixed-currencies", "Mixed currencies",
                    "All products of one order must be priced in the same currency.");
        }
        return currencies.iterator().next();
    }

    /** Read-only lookup before the Catalog call (§4.5). */
    private Optional<StoredResponse> lookup(String userId, UUID key, String hash) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT request_hash, status, response_code, response_body "
                + "FROM idempotency_record WHERE user_id = ? AND key = ? AND expires_at > now()", userId, key);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(stored(rows.getFirst(), hash));
    }

    /**
     * Claims the key in the write transaction, or returns the stored response. A concurrent insert of
     * the same key blocks until the other transaction ends, so the loser sees the completed response
     * (or the reuse conflict) and never creates a second order.
     */
    private StoredResponse claim(String userId, UUID key, String hash) {
        String insert = "INSERT INTO idempotency_record (user_id, key, request_hash, status, expires_at) VALUES "
                + "(?, ?, ?, 'IN_PROGRESS', now() + ?::interval) ON CONFLICT (user_id, key) DO NOTHING";
        String ttl = properties.idempotencyTtl().toMillis() + " milliseconds";
        if (jdbc.update(insert, userId, key, hash, ttl) == 1) {
            return null;
        }
        Map<String, Object> row = jdbc.queryForMap("SELECT request_hash, status, response_code, response_body, "
                + "expires_at <= now() AS expired FROM idempotency_record WHERE user_id = ? AND key = ? FOR UPDATE",
                userId, key);
        if (Boolean.TRUE.equals(row.get("expired"))) {
            jdbc.update("DELETE FROM idempotency_record WHERE user_id = ? AND key = ?", userId, key);
            jdbc.update(insert, userId, key, hash, ttl);
            return null;
        }
        return stored(row, hash);
    }

    private StoredResponse stored(Map<String, Object> row, String hash) {
        if (!hash.equals(row.get("request_hash"))) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "idempotency-key-reused",
                    "Idempotency key reused", "This Idempotency-Key was used for a different request.");
        }
        if (!"COMPLETED".equals(row.get("status"))) {
            throw new ApiException(HttpStatus.CONFLICT, "request-in-progress", "Request in progress",
                    "A request with this Idempotency-Key is still in progress.");
        }
        String body = (String) row.get("response_body");
        UUID orderId = UUID.fromString(json.readTree(body).path("id").asString());
        return new StoredResponse((Integer) row.get("response_code"), body, orderId, true);
    }

    @org.springframework.transaction.annotation.Transactional
    public int purgeExpiredIdempotencyRecords() {
        return jdbc.update("DELETE FROM idempotency_record WHERE ctid IN (SELECT ctid FROM idempotency_record "
                + "WHERE expires_at <= now() LIMIT 1000)");
    }

    // ---- read and cancel --------------------------------------------------------------------

    /** Owner or ADMIN; anyone else gets 404 so order ids cannot be enumerated (§4.5). */
    public OrderView get(UUID orderId, UUID caller, boolean admin) {
        OrderRow order = repository.findOrder(orderId).filter(o -> admin || o.customerId().equals(caller))
                .orElseThrow(OrderService::notFound);
        return view(order);
    }

    public OrderPage list(UUID customerId, int page, int size) {
        if (page < 0 || size < 1 || size > MAX_PAGE_SIZE) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-query", "Invalid query",
                    "page must be >= 0 and size between 1 and " + MAX_PAGE_SIZE + ".");
        }
        List<OrderView> content = repository.ordersOf(customerId, page, size).stream().map(this::view).toList();
        return new OrderPage(content, page, size, repository.countOrdersOf(customerId));
    }

    public record CancelResult(boolean accepted, OrderView order) {
    }

    /** Customer cancel (§4.5, F3, F31): 202 when handed off or already cancelling, 409 otherwise. */
    public CancelResult cancel(UUID orderId, UUID caller, boolean admin) {
        return transactions.execute(status -> {
            OrderRow order = repository.lockOrder(orderId).filter(o -> admin || o.customerId().equals(caller))
                    .orElseThrow(OrderService::notFound);
            CancelOutcome outcome = engine.cancel(order);
            return new CancelResult(outcome != CancelOutcome.CONFLICT, view(orderId));
        });
    }

    private OrderView view(UUID orderId) {
        return view(repository.findOrder(orderId).orElseThrow());
    }

    private OrderView view(OrderRow order) {
        Optional<SagaRow> saga = repository.activeSaga(order.id()).or(() -> repository.latestSaga(order.id()));
        SagaView sagaView = saga.map(s -> new SagaView(s.id(), s.type().name(), s.status().name(),
                s.currentStep().name(), s.trigger().name(), s.generation())).orElse(null);
        List<LineView> lines = repository.lines(order.id()).stream().map(l -> new LineView(l.lineNo(), l.productId(),
                l.sku(), l.name(), l.unitPrice(), l.quantity())).toList();
        return new OrderView(order.id(), order.customerId(), order.status().name(), order.totalAmount(),
                order.currency(), order.sagaGeneration(), repository.unresolvedCase(order.id()).isPresent(), sagaView,
                lines, order.createdAt(), order.updatedAt(), order.version());
    }

    // ---- validation -------------------------------------------------------------------------

    private static void validate(CreateOrderRequest request) {
        String problem = null;
        if (request == null || request.lines() == null || request.lines().isEmpty()
                || request.lines().size() > MAX_LINES) {
            problem = "lines must contain between 1 and " + MAX_LINES + " lines.";
        } else {
            Set<UUID> seen = new HashSet<>();
            for (LineRequest line : request.lines()) {
                if (line == null || line.productId() == null || line.quantity() == null) {
                    problem = "Every line needs productId and quantity.";
                } else if (line.quantity() < 1 || line.quantity() > MAX_QUANTITY) {
                    problem = "quantity must be between 1 and " + MAX_QUANTITY + ".";
                } else if (!seen.add(line.productId())) {
                    problem = "Each product may appear in only one line.";
                }
                if (problem != null) {
                    break;
                }
            }
        }
        if (problem != null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", problem);
        }
    }

    private static UUID parseKey(String header) {
        try {
            if (header != null && header.length() == 36) {
                return UUID.fromString(header);
            }
        } catch (IllegalArgumentException ignored) {
            // fall through
        }
        throw new ApiException(HttpStatus.BAD_REQUEST, "idempotency-key-required", "Idempotency-Key required",
                "Creating an order requires an Idempotency-Key header holding a UUID.");
    }

    private static String hash(CreateOrderRequest request) {
        StringBuilder canonical = new StringBuilder();
        for (LineRequest line : request.lines()) {
            canonical.append(line.productId()).append(':').append(line.quantity()).append('\n');
        }
        return sha256(canonical.toString());
    }

    private static String sha256(String canonical) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "not-found", "Order not found", "No such order.");
    }
}
