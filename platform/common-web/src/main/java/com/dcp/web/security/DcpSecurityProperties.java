package com.dcp.web.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Token rules shared by every servlet service (PROJECT_SPEC.md §9.1–§9.2).
 *
 * @param issuer        required {@code iss} of every accepted token (Identity's issuer URI)
 * @param jwkSetUri     Identity's JWKS endpoint; absent in Identity itself, which verifies locally
 * @param serviceName   this service's name: the {@code aud} that service tokens for its
 *                      {@code /internal/**} endpoints must carry
 * @param userAudience  the {@code aud} of user access tokens issued for the public API
 * @param serviceClient credentials this service uses to obtain its own service tokens
 */
@ConfigurationProperties("dcp.security")
public record DcpSecurityProperties(
        String issuer,
        String jwkSetUri,
        String serviceName,
        String userAudience,
        ServiceClient serviceClient) {

    public static final String DEFAULT_USER_AUDIENCE = "dcp-api";

    public DcpSecurityProperties {
        if (userAudience == null || userAudience.isBlank()) {
            userAudience = DEFAULT_USER_AUDIENCE;
        }
    }

    /**
     * @param tokenUri     Identity's {@code /oauth2/token}
     * @param clientId     this service's registered client id
     * @param clientSecret supplied by environment variable only; never logged
     */
    public record ServiceClient(String tokenUri, String clientId, String clientSecret) {

        @Override
        public String toString() {
            return "ServiceClient[tokenUri=" + tokenUri + ", clientId=" + clientId + ", clientSecret=***]";
        }
    }
}
