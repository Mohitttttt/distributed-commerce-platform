package com.dcp.inventory.api;

import com.dcp.inventory.stock.StockService;
import com.dcp.inventory.stock.StockService.AdjustmentRequest;
import com.dcp.inventory.stock.StockService.StockView;
import com.dcp.inventory.stock.StockService.StoredResponse;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** ADMIN stock endpoints (PROJECT_SPEC.md §4.4); authorization is in SecurityConfig. */
@RestController
@RequestMapping("/api/v1/inventory")
public class InventoryController {

    private final StockService stock;

    public InventoryController(StockService stock) {
        this.stock = stock;
    }

    @GetMapping("/{sku}")
    public StockView get(@PathVariable String sku) {
        return stock.get(sku);
    }

    /** Restock or correction; replays the stored response for a repeated Idempotency-Key. */
    @PostMapping("/{sku}/adjustments")
    public ResponseEntity<String> adjust(@PathVariable String sku,
                                         @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                         @RequestBody AdjustmentRequest request, Authentication authentication) {
        StoredResponse response = stock.adjust(authentication.getName(), key, sku, request);
        return ResponseEntity.status(response.status()).contentType(MediaType.APPLICATION_JSON)
                .header("Idempotent-Replayed", String.valueOf(response.replayed())).body(response.body());
    }
}
