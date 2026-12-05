package com.dcp.identity.token.application;

import com.dcp.identity.config.IdentityProperties;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.JWSAlgorithm;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * The active RS256 signing key plus the public halves of retired keys (PROJECT_SPEC.md §4.2:
 * rotation via {@code kid}). Keys are read from PEM files whose paths come from the environment;
 * the private key never leaves this class except as the signer.
 */
public final class SigningKeys {

    private static final int MIN_RSA_BITS = 2048;

    private final RSAKey active;
    private final JWKSet publicSet;

    private SigningKeys(RSAKey active, JWKSet publicSet) {
        this.active = active;
        this.publicSet = publicSet;
    }

    public static SigningKeys load(IdentityProperties.Signing signing) {
        try {
            RSAPrivateCrtKey privateKey = readPrivateKey(Path.of(signing.privateKeyPath()));
            KeyFactory factory = KeyFactory.getInstance("RSA");
            RSAPublicKey publicKey = (RSAPublicKey) factory.generatePublic(
                    new RSAPublicKeySpec(privateKey.getModulus(), privateKey.getPublicExponent()));
            if (publicKey.getModulus().bitLength() < MIN_RSA_BITS) {
                throw new IllegalStateException("JWT signing key must be at least " + MIN_RSA_BITS + " bits");
            }
            RSAKey active = new RSAKey.Builder(publicKey).privateKey(privateKey)
                    .keyID(signing.keyId()).keyUse(KeyUse.SIGNATURE).algorithm(JWSAlgorithm.RS256).build();

            List<com.nimbusds.jose.jwk.JWK> published = new ArrayList<>();
            published.add(active.toPublicJWK());
            for (IdentityProperties.PublicKeyRef previous : signing.previousKeys()) {
                if (previous.keyId().equals(signing.keyId())) {
                    throw new IllegalStateException("A previous key reuses the active kid " + signing.keyId());
                }
                RSAPublicKey key = readPublicKey(Path.of(previous.publicKeyPath()));
                published.add(new RSAKey.Builder(key).keyID(previous.keyId()).keyUse(KeyUse.SIGNATURE)
                        .algorithm(JWSAlgorithm.RS256).build());
            }
            return new SigningKeys(active, new JWKSet(published));
        } catch (IOException | GeneralSecurityException e) {
            // The message names the problem but never key material.
            throw new IllegalStateException("Cannot load JWT signing keys: " + e.getClass().getSimpleName(), e);
        }
    }

    public RSAKey active() {
        return active;
    }

    /** Public keys only: safe to serve at {@code /.well-known/jwks.json}. */
    public JWKSet publicJwkSet() {
        return publicSet;
    }

    private static RSAPrivateCrtKey readPrivateKey(Path path) throws IOException, GeneralSecurityException {
        byte[] der = pemBody(path, "PRIVATE KEY");
        return (RSAPrivateCrtKey) KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
    }

    private static RSAPublicKey readPublicKey(Path path) throws IOException, GeneralSecurityException {
        byte[] der = pemBody(path, "PUBLIC KEY");
        return (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(der));
    }

    private static byte[] pemBody(Path path, String type) throws IOException {
        String pem = Files.readString(path, StandardCharsets.US_ASCII);
        String begin = "-----BEGIN " + type + "-----";
        String end = "-----END " + type + "-----";
        int from = pem.indexOf(begin);
        int to = pem.indexOf(end);
        if (from < 0 || to < from) {
            throw new IOException("Expected a PEM '" + type + "' block (PKCS#8 / X.509 SubjectPublicKeyInfo)");
        }
        String body = pem.substring(from + begin.length(), to).replaceAll("\\s", "");
        return Base64.getDecoder().decode(body);
    }
}
