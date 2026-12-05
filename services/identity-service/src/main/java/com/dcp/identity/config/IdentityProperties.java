package com.dcp.identity.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Identity configuration (PROJECT_SPEC.md §4.2, §9). Secrets (signing key, client secrets,
 * bootstrap admin password) come from environment variables only and have no defaults.
 */
@Validated
@ConfigurationProperties("dcp.identity")
public record IdentityProperties(
        @NotBlank String issuer,
        @NotNull Duration accessTokenTtl,
        @NotNull Duration refreshTokenTtl,
        @NotNull Duration serviceTokenTtl,
        @Valid @NotNull Signing signing,
        @Min(10) @Max(14) int bcryptStrength,
        @Valid @NotNull Lockout lockout,
        @Valid @NotNull Throttle throttle,
        @NotBlank String clientIpHeader,
        @Valid BootstrapAdmin bootstrapAdmin,
        @Valid List<ServiceClient> serviceClients) {

    public IdentityProperties {
        serviceClients = serviceClients == null ? List.of() : List.copyOf(serviceClients);
    }

    /**
     * @param privateKeyPath PEM (PKCS#8) RSA private key used to sign every token
     * @param keyId          {@code kid} of the active key
     * @param previousKeys   public keys of retired signing keys, still published in the JWKS so
     *                       tokens they signed verify until they expire (key rotation)
     */
    public record Signing(@NotBlank String privateKeyPath, @NotBlank String keyId,
                          @Valid List<PublicKeyRef> previousKeys) {

        public Signing {
            previousKeys = previousKeys == null ? List.of() : List.copyOf(previousKeys);
        }
    }

    public record PublicKeyRef(@NotBlank String keyId, @NotBlank String publicKeyPath) {
    }

    /** Exponential lockout (§9.3): {@code threshold} failures lock for {@code base}, doubling up to {@code max}. */
    public record Lockout(@Min(1) int threshold, @NotNull Duration base, @NotNull Duration max) {
    }

    /**
     * Login IP throttling (§9.3). The local fallback must be stricter than the shared limit.
     */
    public record Throttle(@Min(1) int limit, @NotNull Duration window,
                           @Min(1) int fallbackLimit, @NotNull Duration fallbackWindow,
                           @Min(100) int fallbackMaxTrackedClients) {

        public Throttle {
            if (fallbackLimit > limit) {
                throw new IllegalArgumentException("dcp.identity.throttle.fallback-limit must not exceed limit");
            }
        }
    }

    public record BootstrapAdmin(String email, String password) {

        public boolean configured() {
            return email != null && !email.isBlank() && password != null && !password.isBlank();
        }

        @Override
        public String toString() {
            return "BootstrapAdmin[email=" + email + ", password=***]";
        }
    }

    /**
     * A registered service identity (§9.2). Scopes and audiences are space-separated.
     */
    public record ServiceClient(@NotBlank String clientId, @NotBlank String secret,
                                @NotBlank String scopes, @NotBlank String audiences) {

        @Override
        public String toString() {
            return "ServiceClient[clientId=" + clientId + ", secret=***, scopes=" + scopes + ", audiences="
                    + audiences + "]";
        }
    }
}
