package com.dcp.gateway.security;

import java.util.List;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtValidators;

/**
 * What the edge accepts (PROJECT_SPEC.md §4.1): a user token from Identity: signature (decoder),
 * expiry, issuer, the public API audience, the standard claims, and no {@code SERVICE} role.
 * Service tokens are for {@code /internal/**}, which the gateway never routes. These rules mirror
 * {@code common-web}'s user-token rules; the gateway cannot depend on that servlet module.
 */
public final class EdgeTokenValidators {

    private EdgeTokenValidators() {
    }

    public static OAuth2TokenValidator<Jwt> userTokens(String issuer, String userAudience) {
        return new DelegatingOAuth2TokenValidator<>(
                JwtValidators.createDefaultWithIssuer(issuer),
                jwt -> jwt.getAudience() != null && jwt.getAudience().contains(userAudience)
                        ? OAuth2TokenValidatorResult.success()
                        : failure("The token audience is not accepted"),
                jwt -> jwt.getSubject() != null && jwt.getId() != null && jwt.getIssuedAt() != null
                        && jwt.getExpiresAt() != null
                        ? OAuth2TokenValidatorResult.success()
                        : failure("The token lacks required claims"),
                jwt -> {
                    List<String> roles = jwt.getClaimAsStringList("roles");
                    return roles != null && roles.contains("SERVICE")
                            ? failure("Service tokens are not accepted at the edge")
                            : OAuth2TokenValidatorResult.success();
                });
    }

    private static OAuth2TokenValidatorResult failure(String description) {
        return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", description, null));
    }
}
