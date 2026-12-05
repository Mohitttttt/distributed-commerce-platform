package com.dcp.test;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Mints RS256 tokens shaped like Identity's (PROJECT_SPEC.md §9.1–§9.2) for tests of services
 * that verify them. Each instance has its own random key pair, so a token from another instance
 * models a forged signature.
 */
public final class TestTokens {

    public static final String ISSUER = "http://identity-service:8081";
    public static final String USER_AUDIENCE = "dcp-api";

    private final RSAKey key;

    public TestTokens() {
        this("test-key-" + UUID.randomUUID());
    }

    public TestTokens(String keyId) {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            KeyPair pair = generator.generateKeyPair();
            this.key = new RSAKey.Builder((RSAPublicKey) pair.getPublic())
                    .privateKey((RSAPrivateKey) pair.getPrivate())
                    .keyID(keyId)
                    .build();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public RSAPublicKey publicKey() {
        try {
            return key.toRSAPublicKey();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The public JWKS document, as Identity serves it. */
    public String jwksJson() {
        return new JWKSet(key.toPublicJWK()).toString();
    }

    public String customer(String userId) {
        return user(userId, List.of("CUSTOMER"));
    }

    public String admin(String userId) {
        return user(userId, List.of("CUSTOMER", "ADMIN"));
    }

    public String user(String userId, List<String> roles) {
        return sign(claims -> claims.subject(userId).audience(USER_AUDIENCE).claim("roles", roles));
    }

    public String service(String serviceName, String audience, String scope) {
        return sign(claims -> claims.subject("service:" + serviceName).audience(audience)
                .claim("roles", List.of("SERVICE")).claim("scope", scope));
    }

    /** A standard token (issuer, 5-minute lifetime, jti) customised by {@code customizer}. */
    public String sign(Consumer<JWTClaimsSet.Builder> customizer) {
        Instant now = Instant.now();
        JWTClaimsSet.Builder claims = new JWTClaimsSet.Builder()
                .issuer(ISSUER)
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plus(Duration.ofMinutes(5))))
                .jwtID(UUID.randomUUID().toString());
        customizer.accept(claims);
        try {
            SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(),
                    claims.build());
            jwt.sign(new RSASSASigner(key));
            return jwt.serialize();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }
}
