package com.dcp.identity.token.application;

import com.dcp.identity.config.IdentityProperties;
import com.dcp.web.id.UuidV7;
import com.dcp.web.security.DcpSecurityProperties;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Signs user and service access tokens with the active key (PROJECT_SPEC.md §9.1–§9.2). Token
 * lifetimes are in-process time and therefore use the injected {@link Clock}.
 */
@Component
public class TokenIssuer {

    private final SigningKeys keys;
    private final IdentityProperties properties;
    private final DcpSecurityProperties securityProperties;
    private final Clock clock;
    private final RSASSASigner signer;

    public TokenIssuer(SigningKeys keys, IdentityProperties properties, DcpSecurityProperties securityProperties,
                       Clock clock) {
        this.keys = keys;
        this.properties = properties;
        this.securityProperties = securityProperties;
        this.clock = clock;
        try {
            this.signer = new RSASSASigner(keys.active());
        } catch (JOSEException e) {
            throw new IllegalStateException("Cannot create the token signer", e);
        }
    }

    public IssuedToken userAccessToken(UUID userId, Collection<String> roles) {
        return sign(new JWTClaimsSet.Builder()
                .subject(userId.toString())
                .audience(securityProperties.userAudience())
                .claim("roles", List.copyOf(roles)), properties.accessTokenTtl());
    }

    public IssuedToken serviceAccessToken(String clientId, String audience, String scope) {
        return sign(new JWTClaimsSet.Builder()
                .subject("service:" + clientId)
                .audience(audience)
                .claim("roles", List.of("SERVICE"))
                .claim("scope", scope), properties.serviceTokenTtl());
    }

    private IssuedToken sign(JWTClaimsSet.Builder claims, Duration ttl) {
        Instant now = clock.instant();
        Instant expiresAt = now.plus(ttl);
        claims.issuer(properties.issuer())
                .issueTime(Date.from(now))
                .expirationTime(Date.from(expiresAt))
                .jwtID(UuidV7.generate(clock).toString());
        JWSHeader header = new JWSHeader.Builder(JWSAlgorithm.RS256)
                .keyID(keys.active().getKeyID())
                .type(JOSEObjectType.JWT)
                .build();
        SignedJWT jwt = new SignedJWT(header, claims.build());
        try {
            jwt.sign(signer);
        } catch (JOSEException e) {
            throw new IllegalStateException("Token signing failed", e);
        }
        return new IssuedToken(jwt.serialize(), ttl.toSeconds());
    }

    public record IssuedToken(String value, long expiresInSeconds) {
    }
}
