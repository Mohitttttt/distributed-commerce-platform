package com.dcp.web.security;

import java.util.List;
import java.util.Set;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtValidators;

/**
 * Validators every service applies to incoming tokens: signature (by the decoder), expiry,
 * issuer, and an audience that is either the public API audience or this service's own name.
 * Which of the two an endpoint accepts is decided per endpoint by {@link DcpAuthorization}.
 */
public final class DcpTokenValidators {

    private DcpTokenValidators() {
    }

    public static OAuth2TokenValidator<Jwt> forService(DcpSecurityProperties properties) {
        Set<String> audiences = properties.serviceName() == null
                ? Set.of(properties.userAudience())
                : Set.of(properties.userAudience(), properties.serviceName());
        return new DelegatingOAuth2TokenValidator<>(
                JwtValidators.createDefaultWithIssuer(properties.issuer()),
                audienceAnyOf(audiences),
                requiredClaims());
    }

    static OAuth2TokenValidator<Jwt> audienceAnyOf(Set<String> accepted) {
        return jwt -> {
            List<String> audience = jwt.getAudience();
            if (audience != null && audience.stream().anyMatch(accepted::contains)) {
                return OAuth2TokenValidatorResult.success();
            }
            return OAuth2TokenValidatorResult.failure(
                    new OAuth2Error("invalid_token", "The token audience is not accepted", null));
        };
    }

    /** Claims the platform always issues (PROJECT_SPEC.md §9.1); a token without them is foreign. */
    static OAuth2TokenValidator<Jwt> requiredClaims() {
        return jwt -> jwt.getSubject() != null && jwt.getId() != null && jwt.getIssuedAt() != null
                && jwt.getExpiresAt() != null
                ? OAuth2TokenValidatorResult.success()
                : OAuth2TokenValidatorResult.failure(
                        new OAuth2Error("invalid_token", "The token lacks required claims", null));
    }
}
