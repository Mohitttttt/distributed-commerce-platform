package com.dcp.gateway.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Edge configuration (PROJECT_SPEC.md §4.1, §9.3, §9.4).
 *
 * @param issuer         required {@code iss} of user tokens
 * @param jwkSetUri      Identity's JWKS endpoint (cached by the decoder)
 * @param userAudience   {@code aud} of user tokens; service tokens are never accepted at the edge
 * @param corsAllowedOrigins exact origins allowed by CORS; empty means no cross-origin access
 * @param rateLimit      token-bucket limits, shared (Redis) and local fallback
 */
@Validated
@ConfigurationProperties("dcp.gateway")
public record GatewayProperties(
        @NotBlank String issuer,
        @NotBlank String jwkSetUri,
        @NotBlank String userAudience,
        List<String> corsAllowedOrigins,
        @Valid @NotNull RateLimit rateLimit) {

    public GatewayProperties {
        corsAllowedOrigins = corsAllowedOrigins == null ? List.of() : List.copyOf(corsAllowedOrigins);
    }

    /**
     * Limits per bucket kind. {@code auth} applies to {@code /api/v1/auth/**} (keyed by client IP);
     * {@code api} to everything else (keyed by user, or IP when anonymous). The fallback limits
     * apply while Redis is unavailable: stricter for auth (fail closed to local limits), normal for
     * the rest; never unlimited.
     */
    public record RateLimit(@Valid @NotNull Bucket api, @Valid @NotNull Bucket auth,
                            @Valid @NotNull Bucket fallbackApi, @Valid @NotNull Bucket fallbackAuth,
                            @Min(100) int fallbackMaxTrackedKeys) {

        public RateLimit {
            if (fallbackAuth.capacity() > auth.capacity()
                    || fallbackAuth.refillPerSecond() > auth.refillPerSecond()) {
                throw new IllegalArgumentException("dcp.gateway.rate-limit.fallback-auth must be stricter than auth");
            }
        }
    }

    /** Token bucket: up to {@code capacity} requests at once, refilled at {@code refillPerSecond}. */
    public record Bucket(@Min(1) int capacity, @DecimalMin(value = "0.001") double refillPerSecond) {
    }
}
