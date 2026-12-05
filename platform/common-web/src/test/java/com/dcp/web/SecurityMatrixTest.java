package com.dcp.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.dcp.test.TestTokens;
import com.dcp.web.testapp.TestApplication;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * The user/service token separation of PROJECT_SPEC.md §9.2 as a matrix: every kind of token
 * against every kind of endpoint, plus forged, expired and foreign tokens.
 */
@SpringBootTest(classes = TestApplication.class, properties = {
        "dcp.security.issuer=" + TestTokens.ISSUER,
        "dcp.security.service-name=test-service"
})
@AutoConfigureMockMvc
class SecurityMatrixTest {

    private static final TestTokens TOKENS = TestApplication.TOKENS;
    private static final String SCOPE = "catalog.products.read";

    private static final String USER = "/api/v1/things";
    private static final String ADMIN = "/api/v1/admin/things";
    private static final String INTERNAL = "/internal/v1/things";
    private static final String PUBLIC = "/api/v1/public";

    @Autowired
    private MockMvc mvc;

    static Stream<Arguments> matrix() {
        String customer = TOKENS.customer("user-1");
        String admin = TOKENS.admin("admin-1");
        String service = TOKENS.service("order-service", "test-service", SCOPE);
        String serviceWrongScope = TOKENS.service("order-service", "test-service", "inventory.reservations.read");
        String serviceForOtherService = TOKENS.service("order-service", "other-service", SCOPE);
        String serviceWithUserAudience = TOKENS.service("order-service", TestTokens.USER_AUDIENCE, SCOPE);
        String userTokenForService = TOKENS.sign(claims -> claims.subject("user-1").audience("test-service")
                .claim("roles", List.of("CUSTOMER", "ADMIN")).claim("scope", SCOPE));
        String expired = TOKENS.sign(claims -> claims.subject("user-1").audience(TestTokens.USER_AUDIENCE)
                .claim("roles", List.of("CUSTOMER"))
                .issueTime(Date.from(Instant.now().minusSeconds(3600)))
                .expirationTime(Date.from(Instant.now().minusSeconds(1800))));
        String forged = new TestTokens(/* different key */).customer("user-1");
        String foreignIssuer = TOKENS.sign(claims -> claims.issuer("http://evil.example").subject("user-1")
                .audience(TestTokens.USER_AUDIENCE).claim("roles", List.of("ADMIN")));
        String noJti = TOKENS.sign(claims -> claims.jwtID(null).subject("user-1")
                .audience(TestTokens.USER_AUDIENCE).claim("roles", List.of("CUSTOMER")));

        return Stream.of(
                //                                        user  admin internal public
                row("no token", null, 401, 401, 401, 200),
                row("customer", customer, 200, 403, 403, 200),
                row("admin", admin, 200, 200, 403, 200),
                row("service token for this service", service, 403, 403, 200, 200),
                row("service token, wrong scope", serviceWrongScope, 403, 403, 403, 200),
                row("service token, user audience", serviceWithUserAudience, 403, 403, 403, 200),
                row("user token with service audience", userTokenForService, 403, 403, 403, 200),
                row("service token for another service", serviceForOtherService, 401, 401, 401, 401),
                row("expired", expired, 401, 401, 401, 401),
                row("forged signature", forged, 401, 401, 401, 401),
                row("foreign issuer", foreignIssuer, 401, 401, 401, 401),
                row("missing jti", noJti, 401, 401, 401, 401));
    }

    private static Arguments row(String name, String token, int user, int admin, int internal, int open) {
        return Arguments.of(name, token, user, admin, internal, open);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("matrix")
    void tokenKindsAreConfinedToTheirEndpoints(String name, String token, int user, int admin, int internal,
                                               int open) throws Exception {
        assertStatus(USER, token, user);
        assertStatus(ADMIN, token, admin);
        assertStatus(INTERNAL, token, internal);
        assertStatus(PUBLIC, token, open);
    }

    private void assertStatus(String path, String token, int expected) throws Exception {
        MockHttpServletRequestBuilder request = get(path);
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        int actual = mvc.perform(request).andReturn().getResponse().getStatus();
        assertThat(actual).as(path).isEqualTo(expected);
    }

    @Test
    void rejectionsAreProblemDocumentsWithACorrelationId() throws Exception {
        mvc.perform(get(USER).header("X-Correlation-Id", "corr-12345678"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate", "Bearer"))
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.status").value(401))
                .andExpect(jsonPath("$.type").value("urn:problem-type:dcp:unauthorized"))
                .andExpect(jsonPath("$.instance").value(USER))
                .andExpect(jsonPath("$.correlationId").value("corr-12345678"));

        mvc.perform(get(ADMIN).header("Authorization", "Bearer " + TOKENS.customer("user-1")))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.type").value("urn:problem-type:dcp:forbidden"))
                .andExpect(jsonPath("$.correlationId").exists());
    }

    @Test
    void validationFailuresListEveryInvalidField() throws Exception {
        mvc.perform(post(USER).header("Authorization", "Bearer " + TOKENS.customer("user-1"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"far-too-long-name\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.type").value("urn:problem-type:dcp:validation-failed"))
                .andExpect(jsonPath("$.errors[0].field").value("name"))
                .andExpect(jsonPath("$.errors[0].message").exists())
                .andExpect(jsonPath("$.correlationId").exists());
    }

    @Test
    void malformedJsonIsABadRequestProblem() throws Exception {
        mvc.perform(post(USER).header("Authorization", "Bearer " + TOKENS.customer("user-1"))
                        .contentType(MediaType.APPLICATION_JSON).content("{not json"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.type").value("urn:problem-type:dcp:bad-request"))
                .andExpect(jsonPath("$.correlationId").exists());
    }

    @Test
    void apiExceptionsKeepTheirStatusTypeAndDetail() throws Exception {
        mvc.perform(get("/api/v1/conflict").header("Authorization", "Bearer " + TOKENS.customer("user-1")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.type").value("urn:problem-type:dcp:thing-conflict"))
                .andExpect(jsonPath("$.detail").value("The thing already exists."));
    }

    @Test
    void unexpectedErrorsRevealNothingInternal() throws Exception {
        String body = mvc.perform(get("/api/v1/broken")
                        .header("Authorization", "Bearer " + TOKENS.customer("user-1")))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.type").value("urn:problem-type:dcp:internal-error"))
                .andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain("SELECT").doesNotContain("IllegalStateException").doesNotContain("at com.");
    }

    @Test
    void correlationIdIsEchoedWhenWellFormedAndReplacedOtherwise() throws Exception {
        mvc.perform(get(PUBLIC).header("X-Correlation-Id", "abc-12345678"))
                .andExpect(header().string("X-Correlation-Id", "abc-12345678"));

        String replaced = mvc.perform(get(PUBLIC).header("X-Correlation-Id", "bad id\r\ninjected"))
                .andReturn().getResponse().getHeader("X-Correlation-Id");
        assertThat(replaced).matches("[0-9a-f-]{36}");

        String generated = mvc.perform(get(PUBLIC)).andReturn().getResponse().getHeader("X-Correlation-Id");
        assertThat(generated).matches("[0-9a-f-]{36}");
    }
}
