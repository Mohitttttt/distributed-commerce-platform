package com.dcp.order.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Where and how often reconciliation runs ({@code dcp.order.reconciliation.*}; the decision budget
 * itself is {@code dcp.reconciliation.*}, §6.7).
 *
 * @param inventoryUrl Inventory's base URL for {@code GET /internal/v1/reservations} (never routed by
 *                     the gateway)
 * @param paymentUrl   Payment's base URL for {@code GET /internal/v1/payments}
 * @param job          the case job (§6.8.2) and case-fence re-issue (F38)
 * @param sweep        the invariant sweep (§6.8.6)
 */
@Validated
@ConfigurationProperties("dcp.order.reconciliation")
public record ReconciliationProperties(@NotBlank String inventoryUrl, @NotBlank String paymentUrl,
                                       @Valid @NotNull Job job, @Valid @NotNull Sweep sweep) {

    public record Job(boolean enabled, @NotNull Duration interval, @Min(1) @Max(500) int batchSize) {
    }

    /**
     * @param recheckAfter a final order is checked again after this long
     */
    public record Sweep(boolean enabled, @NotNull Duration interval, @NotNull Duration recheckAfter,
                        @Min(1) @Max(500) int batchSize) {
    }
}
