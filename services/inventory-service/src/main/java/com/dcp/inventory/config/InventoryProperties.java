package com.dcp.inventory.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Inventory settings ({@code dcp.inventory.*}), validated at startup.
 *
 * @param maxLease        the furthest a {@code ReserveInventory} lease may lie beyond database
 *                        now; later leases are refused (§6.7 rule 1)
 * @param receiptHistory  receipts included in snapshots and status queries (§6.8.3.1)
 * @param sweeper         the lease-expiry sweeper
 */
@Validated
@ConfigurationProperties("dcp.inventory")
public record InventoryProperties(@NotNull Duration maxLease, @Min(1) @Max(500) int receiptHistory,
                                  @Valid @NotNull Sweeper sweeper) {

    /**
     * @param enabled   run the sweeper in this instance
     * @param interval  delay between sweeps
     * @param batchSize reservations expired per transaction
     */
    public record Sweeper(boolean enabled, @NotNull Duration interval, @Min(1) @Max(1000) int batchSize) {
    }
}
