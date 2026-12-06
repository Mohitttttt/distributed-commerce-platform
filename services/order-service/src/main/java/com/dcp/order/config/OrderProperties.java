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
 * Order service settings ({@code dcp.order.*}).
 *
 * @param idempotencyTtl how long a stored order-creation response is kept (§8.1)
 * @param catalog        the Catalog batch endpoint used for the price snapshot (§4.5, F18)
 * @param scheduler      the saga deadline scheduler
 * @param serviceClient  this service's Identity client for service tokens (§9.2); the secret is never
 *                       logged
 */
@Validated
@ConfigurationProperties("dcp.order")
public record OrderProperties(@NotNull Duration idempotencyTtl, @Valid @NotNull Catalog catalog,
                              @Valid @NotNull Scheduler scheduler, @Valid @NotNull ServiceClient serviceClient) {

    /**
     * @param baseUrl  Catalog's base URL (the internal endpoint is never routed by the gateway)
     * @param timeout  per-attempt read timeout (F18: 2 s)
     * @param attempts total attempts (F18: one retry)
     */
    public record Catalog(@NotBlank String baseUrl, @NotNull Duration timeout, @Min(1) @Max(3) int attempts) {
    }

    public record ServiceClient(@NotBlank String tokenUri, @NotBlank String clientId, @NotBlank String clientSecret) {

        @Override
        public String toString() {
            return "ServiceClient[tokenUri=" + tokenUri + ", clientId=" + clientId + "]";
        }
    }

    /**
     * @param enabled   run deadlines in this instance
     * @param interval  delay between passes
     * @param batchSize due items handled per pass
     */
    public record Scheduler(boolean enabled, @NotNull Duration interval, @Min(1) @Max(1000) int batchSize) {
    }
}
