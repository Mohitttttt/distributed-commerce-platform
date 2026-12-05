package com.dcp.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dcp.identity.config.IdentityProperties;
import com.dcp.identity.token.application.SigningKeys;
import com.nimbusds.jose.jwk.JWK;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Key loading and rotation (PROJECT_SPEC.md §4.2: JWKS supports rotation via {@code kid}). */
class SigningKeysTest {

    @TempDir
    Path dir;

    @Test
    void publishesTheActiveAndPreviousPublicKeysOnly() throws Exception {
        Path active = write("active.pem", "PRIVATE KEY", generate(2048).getPrivate().getEncoded());
        Path previous = write("previous.pem", "PUBLIC KEY", generate(2048).getPublic().getEncoded());

        SigningKeys keys = SigningKeys.load(new IdentityProperties.Signing(active.toString(), "k2",
                List.of(new IdentityProperties.PublicKeyRef("k1", previous.toString()))));

        assertThat(keys.active().getKeyID()).isEqualTo("k2");
        assertThat(keys.active().isPrivate()).isTrue();
        assertThat(keys.publicJwkSet().getKeys()).extracting(JWK::getKeyID).containsExactly("k2", "k1");
        assertThat(keys.publicJwkSet().getKeys()).noneMatch(JWK::isPrivate);
    }

    @Test
    void rejectsWeakKeysReusedKidsAndNonPemFiles() throws Exception {
        Path weak = write("weak.pem", "PRIVATE KEY", generate(1024).getPrivate().getEncoded());
        assertThatThrownBy(() -> SigningKeys.load(new IdentityProperties.Signing(weak.toString(), "k", List.of())))
                .hasMessageContaining("2048");

        Path active = write("active.pem", "PRIVATE KEY", generate(2048).getPrivate().getEncoded());
        Path previous = write("previous.pem", "PUBLIC KEY", generate(2048).getPublic().getEncoded());
        assertThatThrownBy(() -> SigningKeys.load(new IdentityProperties.Signing(active.toString(), "same",
                List.of(new IdentityProperties.PublicKeyRef("same", previous.toString())))))
                .hasMessageContaining("reuses the active kid");

        Path garbage = dir.resolve("garbage.pem");
        Files.writeString(garbage, "not a key");
        assertThatThrownBy(() -> SigningKeys.load(new IdentityProperties.Signing(garbage.toString(), "k", List.of())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining("not a key");
    }

    private static KeyPair generate(int bits) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(bits);
        return generator.generateKeyPair();
    }

    private Path write(String name, String type, byte[] der) throws Exception {
        Path file = dir.resolve(name);
        Files.writeString(file, AbstractIdentityIT.pem(type, der), StandardCharsets.US_ASCII);
        return file;
    }
}
