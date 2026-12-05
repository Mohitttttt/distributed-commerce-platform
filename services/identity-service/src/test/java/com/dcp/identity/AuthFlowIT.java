package com.dcp.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** Registration, login, token shape, JWKS, refresh rotation and logout (PROJECT_SPEC.md §4.2). */
class AuthFlowIT extends IdentityIntegrationTest {

    @Test
    void registrationIsAcceptedIdenticallyForNewAndExistingEmails() {
        String email = uniqueEmail();
        Http.Response first = http.post("/api/v1/auth/register", Http.json("email", email, "password", GOOD_PASSWORD))
                .assertStatus(202);
        Http.Response second = http.post("/api/v1/auth/register",
                Http.json("email", email.toUpperCase(), "password", "Another-Strong-Pass-77")).assertStatus(202);

        assertThat(second.body()).isEqualTo(first.body());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM users WHERE email = ?", Long.class, email)).isOne();
        assertThat(jdbc.queryForList("SELECT ur.role FROM user_roles ur JOIN users u ON u.id = ur.user_id "
                + "WHERE u.email = ?", String.class, email)).containsExactly("CUSTOMER");
    }

    @Test
    void weakPasswordsAreRejectedWithFieldErrors() {
        Http.Response tooShort = http.post("/api/v1/auth/register",
                Http.json("email", uniqueEmail(), "password", "short")).assertStatus(400);
        assertThat(tooShort.header("Content-Type")).startsWith("application/problem+json");
        assertThat(tooShort.json().get("errors").get(0).get("field").asString()).isEqualTo("password");
        assertThat(tooShort.json().get("correlationId")).isNotNull();

        http.post("/api/v1/auth/register", Http.json("email", uniqueEmail(), "password", "Password1234"))
                .assertStatus(400);
        http.post("/api/v1/auth/register", Http.json("email", "not-an-email", "password", GOOD_PASSWORD))
                .assertStatus(400);
        http.post("/api/v1/auth/register", "{\"email\":\"x@dcp.test\",\"password\":\"" + GOOD_PASSWORD
                + "\",\"role\":\"ADMIN\"}").assertStatus(400);
    }

    @Test
    void loginIssuesAShortLivedUserTokenSignedByAPublishedKey() throws Exception {
        String email = uniqueEmail();
        Http.Response login = registerAndLogin(email);

        assertThat(login.text("tokenType")).isEqualTo("Bearer");
        assertThat(login.json().get("expiresIn").asLong()).isEqualTo(900);
        assertThat(login.text("refreshToken")).matches("[A-Za-z0-9_-]{43}");
        assertThat(login.header("Cache-Control")).contains("no-store");

        SignedJWT jwt = SignedJWT.parse(login.text("accessToken"));
        assertThat(jwt.getHeader().getKeyID()).isEqualTo(KEY_ID);
        JWKSet jwks = JWKSet.parse(http.get("/.well-known/jwks.json").assertStatus(200).body());
        RSAKey published = (RSAKey) jwks.getKeyByKeyId(KEY_ID);
        assertThat(published.isPrivate()).isFalse();
        assertThat(jwt.verify(new RSASSAVerifier(published))).isTrue();

        JWTClaimsSet claims = jwt.getJWTClaimsSet();
        UUID userId = jdbc.queryForObject("SELECT id FROM users WHERE email = ?", UUID.class, email);
        assertThat(claims.getSubject()).isEqualTo(userId.toString());
        assertThat(claims.getIssuer()).isEqualTo(ISSUER);
        assertThat(claims.getAudience()).containsExactly("dcp-api");
        assertThat(claims.getStringListClaim("roles")).containsExactly("CUSTOMER");
        assertThat(claims.getJWTID()).isNotBlank();
        assertThat(claims.getExpirationTime().toInstant())
                .isCloseTo(claims.getIssueTime().toInstant().plusSeconds(900), within(1, ChronoUnit.SECONDS));
    }

    @Test
    void jwksPublishesNoPrivateKeyMaterial() {
        JsonNode keys = http.get("/.well-known/jwks.json").assertStatus(200).json().get("keys");
        assertThat(keys).hasSize(1);
        JsonNode key = keys.get(0);
        assertThat(key.get("kty").asString()).isEqualTo("RSA");
        assertThat(key.get("use").asString()).isEqualTo("sig");
        assertThat(key.get("alg").asString()).isEqualTo("RS256");
        for (String privateParameter : List.of("d", "p", "q", "dp", "dq", "qi")) {
            assertThat(key.has(privateParameter)).as(privateParameter).isFalse();
        }
    }

    @Test
    void wrongPasswordAndUnknownEmailAreIndistinguishable() {
        String email = uniqueEmail();
        registerAndLogin(email);

        Http.Response wrongPassword = http.post("/api/v1/auth/login",
                Http.json("email", email, "password", "Wrong-Password-1234")).assertStatus(401);
        Http.Response unknown = http.post("/api/v1/auth/login",
                Http.json("email", uniqueEmail(), "password", "Wrong-Password-1234")).assertStatus(401);

        assertThat(wrongPassword.text("type")).isEqualTo(unknown.text("type"));
        assertThat(wrongPassword.text("detail")).isEqualTo(unknown.text("detail"));
    }

    @Test
    void currentUserProfileUsesTheTokenSubject() {
        String email = uniqueEmail();
        String token = registerAndLogin(email).text("accessToken");

        JsonNode me = http.get("/api/v1/users/me", token).assertStatus(200).json();
        assertThat(me.get("email").asString()).isEqualTo(email);
        assertThat(me.get("roles").get(0).asString()).isEqualTo("CUSTOMER");
        assertThat(me.has("passwordHash")).isFalse();

        http.get("/api/v1/users/me").assertStatus(401);
    }

    @Test
    void refreshRotatesTheTokenAndReuseRevokesTheWholeFamily() {
        Http.Response login = registerAndLogin(uniqueEmail());
        String first = login.text("refreshToken");

        Http.Response rotated = http.post("/api/v1/auth/refresh", Http.json("refreshToken", first)).assertStatus(200);
        String second = rotated.text("refreshToken");
        assertThat(second).isNotEqualTo(first);
        assertThat(rotated.text("accessToken")).isNotBlank();

        // An attacker replays the first token: rejected, and the family (incl. `second`) is revoked.
        http.post("/api/v1/auth/refresh", Http.json("refreshToken", first)).assertStatus(401);
        http.post("/api/v1/auth/refresh", Http.json("refreshToken", second)).assertStatus(401);

        UUID family = jdbc.queryForObject("SELECT family_id FROM refresh_tokens WHERE token_hash = encode("
                + "sha256(convert_to(?, 'UTF8')), 'hex')", UUID.class, second);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM refresh_tokens WHERE family_id = ? AND revoked_at IS NULL",
                Long.class, family)).isZero();
    }

    @Test
    void expiredRefreshTokensAreRejected() {
        String refresh = registerAndLogin(uniqueEmail()).text("refreshToken");
        // Database time is authoritative: make the token due relative to now(), never by sleeping.
        jdbc.update("UPDATE refresh_tokens SET expires_at = now() - interval '1 second' "
                + "WHERE token_hash = encode(sha256(convert_to(?, 'UTF8')), 'hex')", refresh);

        http.post("/api/v1/auth/refresh", Http.json("refreshToken", refresh)).assertStatus(401);
    }

    @Test
    void refreshTokensExpireAfterSevenDaysOfDatabaseTime() {
        String refresh = registerAndLogin(uniqueEmail()).text("refreshToken");
        Instant[] times = jdbc.queryForObject("SELECT now(), expires_at FROM refresh_tokens "
                        + "WHERE token_hash = encode(sha256(convert_to(?, 'UTF8')), 'hex')",
                (rs, row) -> new Instant[] {rs.getTimestamp(1).toInstant(), rs.getTimestamp(2).toInstant()}, refresh);
        assertThat(times[1]).isCloseTo(times[0].plus(7, ChronoUnit.DAYS), within(1, ChronoUnit.MINUTES));
    }

    @Test
    void logoutRevokesTheSessionAndIgnoresUnknownTokens() {
        String refresh = registerAndLogin(uniqueEmail()).text("refreshToken");

        http.post("/api/v1/auth/logout", Http.json("refreshToken", refresh)).assertStatus(204);
        http.post("/api/v1/auth/refresh", Http.json("refreshToken", refresh)).assertStatus(401);
        http.post("/api/v1/auth/logout", Http.json("refreshToken", "unknown")).assertStatus(204);
    }

    @Test
    void loginAttemptsAreAuditedAndAppendOnly() {
        String email = uniqueEmail();
        registerAndLogin(email);
        UUID userId = jdbc.queryForObject("SELECT id FROM users WHERE email = ?", UUID.class, email);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM login_attempts WHERE user_id = ? AND outcome = 'SUCCESS'",
                Long.class, userId)).isOne();

        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                        jdbc.update("UPDATE login_attempts SET outcome = 'BAD_CREDENTIALS' WHERE user_id = ?", userId))
                .rootCause().hasMessageContaining("login_attempts is append-only");
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                        jdbc.update("DELETE FROM login_attempts WHERE user_id = ?", userId))
                .rootCause().hasMessageContaining("login_attempts is append-only");
    }

    @Test
    void openApiDocumentsThePublicApiOnly() {
        String spec = http.get("/v3/api-docs").assertStatus(200).body();
        assertThat(spec).contains("/api/v1/auth/login").doesNotContain("/oauth2/token").doesNotContain("/internal/");
    }

    @Test
    void healthIsPublicButOtherActuatorEndpointsAreNot() {
        http.get("/actuator/health").assertStatus(200);
        assertThat(http.get("/actuator/prometheus").assertStatus(200).body()).contains("rate_limiter_fallback_active");
        assertThat(http.get("/actuator/env").status()).isIn(401, 403, 404);
        assertThat(http.get("/actuator/beans").status()).isIn(401, 403, 404);
    }
}
