package com.dcp.inventory.stock;

import com.dcp.events.catalog.ProductEventPayload;
import com.dcp.inventory.command.InventoryRepository;
import com.dcp.inventory.domain.StockLevel;
import com.dcp.web.error.ApiException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/**
 * Stock items: created at zero by {@code ProductCreated}, read and adjusted by ADMIN (§4.4).
 * Adjustments are idempotent by {@code Idempotency-Key} (§8.1): the key is claimed, the stock row
 * changed and the response stored in one transaction, so a concurrent duplicate waits for the first
 * request and then receives its stored response; it never adjusts twice.
 */
@Service
public class StockService {

    private static final Logger log = LoggerFactory.getLogger(StockService.class);

    private final InventoryRepository repository;
    private final JdbcTemplate jdbc;
    private final JsonMapper json;

    public StockService(InventoryRepository repository, JdbcTemplate jdbc, JsonMapper json) {
        this.repository = repository;
        this.jdbc = jdbc;
        this.json = json;
    }

    /** {@code ProductCreated} → a stock item with zero stock; a redelivered or replayed event changes nothing. */
    public void productCreated(ProductEventPayload product) {
        if (product.sku() == null || product.sku().isBlank() || product.productId() == null) {
            throw new com.dcp.messaging.inbox.PermanentMessageException("ProductCreated needs sku and productId");
        }
        if (repository.createStockItem(product.sku(), product.productId())) {
            log.info("Stock item {} created for product {}", product.sku(), product.productId());
        }
    }

    public record StockView(String sku, UUID productId, int onHand, int reserved, int available, long version,
                            Instant updatedAt) {
    }

    @Transactional(readOnly = true)
    public StockView get(String sku) {
        return find(sku);
    }

    private StockView find(String sku) {
        List<StockView> views = jdbc.query("SELECT sku, product_id, on_hand, reserved, version, updated_at "
                        + "FROM stock_item WHERE sku = ?",
                (rs, n) -> new StockView(rs.getString(1), rs.getObject(2, UUID.class), rs.getInt(3), rs.getInt(4),
                        rs.getInt(3) - rs.getInt(4), rs.getLong(5), rs.getTimestamp(6).toInstant()), sku);
        if (views.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "not-found", "Stock item not found",
                    "No stock item exists for this SKU.");
        }
        return views.get(0);
    }

    public enum AdjustmentType { RESTOCK, CORRECTION }

    public record AdjustmentRequest(AdjustmentType type, Integer quantityDelta, String reason) {
    }

    /** A response to send: either just produced or replayed from the idempotency record. */
    public record StoredResponse(int status, String body, boolean replayed) {
    }

    @Transactional
    public StoredResponse adjust(String userId, String idempotencyKey, String sku, AdjustmentRequest request) {
        UUID key = parseKey(idempotencyKey);
        validate(request);
        String hash = hash(sku, request);
        StoredResponse previous = claim(userId, key, hash);
        if (previous != null) {
            return previous;
        }
        StockLevel level = repository.lockStock(sku).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND,
                "not-found", "Stock item not found", "No stock item exists for this SKU."));
        int delta = request.quantityDelta();
        if ((long) level.onHand() + delta < level.reserved()) {
            throw new ApiException(HttpStatus.CONFLICT, "insufficient-unreserved-stock",
                    "Insufficient unreserved stock", "The adjustment would leave less stock than is reserved ("
                    + level.reserved() + ").");
        }
        repository.move(sku, "ADJUSTMENT", delta, 0, null, null, request.type() + ": " + request.reason().strip());
        String body = json.writeValueAsString(find(sku));
        jdbc.update("UPDATE idempotency_record SET status = 'COMPLETED', response_code = 200, response_body = ? "
                + "WHERE user_id = ? AND key = ?", body, userId, key);
        return new StoredResponse(200, body, false);
    }

    /**
     * Claims the key, or returns the stored response of the same request. A concurrent insert of the
     * same key blocks until the other transaction ends, so an IN_PROGRESS row from another live
     * request is never observed here.
     */
    private StoredResponse claim(String userId, UUID key, String hash) {
        String insert = "INSERT INTO idempotency_record (user_id, key, request_hash, status, expires_at) "
                + "VALUES (?, ?, ?, 'IN_PROGRESS', now() + interval '24 hours') ON CONFLICT (user_id, key) DO NOTHING";
        if (jdbc.update(insert, userId, key, hash) == 1) {
            return null;
        }
        Map<String, Object> row = jdbc.queryForMap("SELECT request_hash, status, response_code, response_body, "
                + "expires_at <= now() AS expired FROM idempotency_record WHERE user_id = ? AND key = ? FOR UPDATE",
                userId, key);
        if (Boolean.TRUE.equals(row.get("expired"))) {
            jdbc.update("DELETE FROM idempotency_record WHERE user_id = ? AND key = ?", userId, key);
            jdbc.update(insert, userId, key, hash);
            return null;
        }
        if (!hash.equals(row.get("request_hash"))) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "idempotency-key-reused",
                    "Idempotency key reused", "This Idempotency-Key was used for a different request.");
        }
        if (!"COMPLETED".equals(row.get("status"))) {
            throw new ApiException(HttpStatus.CONFLICT, "request-in-progress", "Request in progress",
                    "A request with this Idempotency-Key is still in progress.");
        }
        return new StoredResponse((Integer) row.get("response_code"), (String) row.get("response_body"), true);
    }

    /** Deletes expired idempotency records (§8.1: 24 h). */
    @Transactional
    public int purgeExpiredIdempotencyRecords() {
        return jdbc.update("DELETE FROM idempotency_record WHERE ctid IN (SELECT ctid FROM idempotency_record "
                + "WHERE expires_at <= now() LIMIT 1000)");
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
                "Adjustments require an Idempotency-Key header holding a UUID.");
    }

    private static void validate(AdjustmentRequest request) {
        String problem = null;
        if (request == null || request.type() == null || request.quantityDelta() == null || request.reason() == null) {
            problem = "type, quantityDelta and reason are required.";
        } else if (request.quantityDelta() == 0 || Math.abs((long) request.quantityDelta()) > 1_000_000) {
            problem = "quantityDelta must be non-zero and at most 1000000 in magnitude.";
        } else if (request.type() == AdjustmentType.RESTOCK && request.quantityDelta() < 0) {
            problem = "A RESTOCK adds stock: quantityDelta must be positive.";
        } else if (request.reason().isBlank() || request.reason().length() > 180) {
            problem = "reason must be 1 to 180 characters.";
        }
        if (problem != null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed", problem);
        }
    }

    private static String hash(String sku, AdjustmentRequest request) {
        try {
            String canonical = sku + "\n" + request.type() + "\n" + request.quantityDelta() + "\n" + request.reason();
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

}
