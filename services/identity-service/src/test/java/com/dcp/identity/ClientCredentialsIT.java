package com.dcp.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.Test;

/** Service identities and the client-credentials grant (PROJECT_SPEC.md §9.2). */
class ClientCredentialsIT extends IdentityIntegrationTest {

    private static final String FORM = "grant_type=client_credentials&audience=catalog-service"
            + "&scope=catalog.products.read";

    @Test
    void issuesAFiveMinuteServiceTokenForTheRequestedAudienceAndScope() throws Exception {
        Http.Response response = http.tokenRequest("order-service", ORDER_CLIENT_SECRET, FORM).assertStatus(200);

        assertThat(response.text("token_type")).isEqualTo("Bearer");
        assertThat(response.json().get("expires_in").asLong()).isEqualTo(300);
        assertThat(response.text("scope")).isEqualTo("catalog.products.read");
        assertThat(response.header("Cache-Control")).contains("no-store");

        JWTClaimsSet claims = SignedJWT.parse(response.text("access_token")).getJWTClaimsSet();
        assertThat(claims.getSubject()).isEqualTo("service:order-service");
        assertThat(claims.getAudience()).containsExactly("catalog-service");
        assertThat(claims.getStringListClaim("roles")).containsExactly("SERVICE");
        assertThat(claims.getStringClaim("scope")).isEqualTo("catalog.products.read");
        assertThat(claims.getIssuer()).isEqualTo(ISSUER);
        assertThat(claims.getJWTID()).isNotBlank();
        assertThat(claims.getExpirationTime().toInstant())
                .isCloseTo(claims.getIssueTime().toInstant().plusSeconds(300), within(1, ChronoUnit.SECONDS));
    }

    @Test
    void omittedScopeGrantsTheClientsScopesForThatAudience() {
        Http.Response response = http.tokenRequest("order-service", ORDER_CLIENT_SECRET,
                "grant_type=client_credentials&audience=catalog-service").assertStatus(200);
        assertThat(response.text("scope")).isEqualTo("catalog.products.read");
        // Reconciliation's payment status query (§6.8): only Payment's own scope for that audience.
        Http.Response payment = http.tokenRequest("order-service", ORDER_CLIENT_SECRET,
                "grant_type=client_credentials&audience=payment-service").assertStatus(200);
        assertThat(payment.text("scope")).isEqualTo("payment.payments.read");
    }

    @Test
    void clientAuthenticationFailuresAreInvalidClient() {
        assertInvalidClient(http.tokenRequest("order-service", "wrong-secret-wrong-secret-0000", FORM));
        assertInvalidClient(http.tokenRequest("unknown-service", ORDER_CLIENT_SECRET, FORM));
        assertInvalidClient(http.tokenRequest(null, null, FORM));
    }

    @Test
    void requestsOutsideTheClientsRegistrationAreRefused() {
        assertError(http.tokenRequest("order-service", ORDER_CLIENT_SECRET,
                "grant_type=client_credentials&audience=notification-service"), "invalid_target");
        assertError(http.tokenRequest("order-service", ORDER_CLIENT_SECRET,
                "grant_type=client_credentials&audience=catalog-service&scope=catalog.products.write"),
                "invalid_scope");
        assertError(http.tokenRequest("order-service", ORDER_CLIENT_SECRET,
                "grant_type=client_credentials&audience=catalog-service&scope=inventory.reservations.read"),
                "invalid_scope");
        assertError(http.tokenRequest("order-service", ORDER_CLIENT_SECRET,
                "grant_type=password&audience=catalog-service"), "unsupported_grant_type");
        assertError(http.tokenRequest("order-service", ORDER_CLIENT_SECRET, "grant_type=client_credentials"),
                "invalid_request");
        assertError(http.tokenRequest("order-service", ORDER_CLIENT_SECRET,
                "grant_type=client_credentials&audience=catalog-service&audience=inventory-service"),
                "invalid_request");
    }

    @Test
    void clientSecretsAreStoredOnlyAsBcryptHashes() {
        String hash = jdbc.queryForObject("SELECT secret_hash FROM service_clients WHERE client_id = 'order-service'",
                String.class);
        assertThat(hash).startsWith("$2").doesNotContain(ORDER_CLIENT_SECRET);
    }

    @Test
    void serviceTokensAreRejectedOnUserEndpoints() {
        String serviceToken = http.tokenRequest("order-service", ORDER_CLIENT_SECRET, FORM)
                .assertStatus(200).text("access_token");
        // Audience catalog-service is not accepted by Identity at all.
        http.get("/api/v1/users/me", serviceToken).assertStatus(401);
    }

    private static void assertInvalidClient(Http.Response response) {
        response.assertStatus(401);
        assertThat(response.text("error")).isEqualTo("invalid_client");
        assertThat(response.header("WWW-Authenticate")).startsWith("Basic");
    }

    private static void assertError(Http.Response response, String error) {
        response.assertStatus(400);
        assertThat(response.text("error")).isEqualTo(error);
        assertThat(response.body()).doesNotContain("access_token");
    }
}
