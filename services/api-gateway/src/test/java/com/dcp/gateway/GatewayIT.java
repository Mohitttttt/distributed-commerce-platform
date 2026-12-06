package com.dcp.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.dcp.gateway.ratelimit.RateLimitFilter;
import com.dcp.test.SharedContainers;
import com.dcp.test.TestTokens;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;

/** Edge behaviour of PROJECT_SPEC.md §4.1 against the real Valkey. */
class GatewayIT extends AbstractGatewayIT {

    @Autowired
    private ReactiveStringRedisTemplate redis;

    @Autowired
    private RateLimitFilter rateLimitFilter;

    @DynamicPropertySource
    static void valkey(DynamicPropertyRegistry registry) {
        GenericContainer<?> valkey = SharedContainers.valkey();
        registry.add("spring.data.redis.host", valkey::getHost);
        registry.add("spring.data.redis.port", () -> valkey.getMappedPort(6379));
        registry.add("spring.data.redis.password", () -> SharedContainers.VALKEY_PASSWORD);
    }

    /** All tests share the client address 127.0.0.1, so each starts with fresh buckets. */
    @BeforeEach
    void resetBuckets() {
        redis.keys("dcp:gateway:ratelimit:*").flatMap(redis::delete).blockLast();
    }

    @Test
    void routesUserRequestsWithSanitisedHeaders() {
        String token = TOKENS.customer("user-1");
        Response response = get("/api/v1/orders/42", token,
                "X-Correlation-Id", "corr-12345678",
                "X-User-Id", "admin-1",
                "X-User-Roles", "ADMIN",
                "X-Real-IP", "6.6.6.6",
                "X-Forwarded-For", "6.6.6.6",
                "Cookie", "session=abc");

        assertThat(response.status()).as(response.body()).isEqualTo(200);
        assertThat(response.header("X-Correlation-Id")).isEqualTo("corr-12345678");
        DownstreamStub.Received forwarded = single();
        assertThat(forwarded.path()).isEqualTo("/api/v1/orders/42");
        assertThat(forwarded.header("Authorization")).isEqualTo("Bearer " + token);
        assertThat(forwarded.header("X-Correlation-Id")).isEqualTo("corr-12345678");
        assertThat(forwarded.header("X-Real-IP")).isEqualTo("127.0.0.1");
        assertThat(forwarded.headers()).doesNotContainKeys("x-user-id", "x-user-roles", "x-forwarded-for", "cookie");
    }

    @Test
    void generatesACorrelationIdWhenMissingOrMalformed() {
        Response generated = get("/api/v1/products", null);
        assertThat(generated.header("X-Correlation-Id")).matches("[0-9a-f-]{36}");
        assertThat(single().header("X-Correlation-Id")).isEqualTo(generated.header("X-Correlation-Id"));

        STUB.clear();
        Response replaced = get("/api/v1/products", null, "X-Correlation-Id", "bad id!");
        assertThat(replaced.header("X-Correlation-Id")).matches("[0-9a-f-]{36}");
    }

    static Stream<Arguments> rejectedTokens() {
        return Stream.of(
                Arguments.of("no token", null),
                Arguments.of("forged signature", new TestTokens().customer("user-1")),
                Arguments.of("expired", TOKENS.sign(c -> c.subject("user-1").audience(TestTokens.USER_AUDIENCE)
                        .claim("roles", List.of("CUSTOMER"))
                        .issueTime(Date.from(Instant.now().minusSeconds(3600)))
                        .expirationTime(Date.from(Instant.now().minusSeconds(1800))))),
                Arguments.of("foreign issuer", TOKENS.sign(c -> c.issuer("http://evil.example").subject("user-1")
                        .audience(TestTokens.USER_AUDIENCE).claim("roles", List.of("CUSTOMER")))),
                Arguments.of("wrong audience", TOKENS.sign(c -> c.subject("user-1").audience("order-service")
                        .claim("roles", List.of("CUSTOMER")))),
                Arguments.of("service token", TOKENS.service("order-service", TestTokens.USER_AUDIENCE,
                        "catalog.products.read")),
                Arguments.of("garbage", "not-a-jwt"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rejectedTokens")
    void invalidTokensAreRejectedBeforeRouting(String name, String token) {
        Response response = get("/api/v1/orders/42", token);

        assertThat(response.status()).isEqualTo(401);
        assertThat(response.header("Content-Type")).startsWith("application/problem+json");
        assertThat(response.header("WWW-Authenticate")).startsWith("Bearer");
        assertThat(response.body()).contains("\"correlationId\"").contains("urn:problem-type:dcp:unauthorized");
        assertThat(STUB.received()).isEmpty();
    }

    @Test
    void publicRoutesNeedNoToken() {
        assertThat(post("/api/v1/auth/login", null, "{}").status()).isEqualTo(200);
        assertThat(get("/api/v1/products/p-1", null).status()).isEqualTo(200);
        assertThat(get("/api/v1/categories", null).status()).isEqualTo(200);
        assertThat(post("/api/v1/categories", null, "{}").status()).as("category writes need a token").isEqualTo(401);
        assertThat(STUB.received()).extracting(DownstreamStub.Received::path)
                .containsExactly("/api/v1/auth/login", "/api/v1/products/p-1", "/api/v1/categories");
    }

    @Test
    void notificationAndOrderAdminRoutesReachTheirServices() {
        String admin = TOKENS.admin("admin-1");
        assertThat(get("/api/v1/notifications", TOKENS.customer("user-1")).status()).isEqualTo(200);
        assertThat(get("/api/v1/admin/reconciliation-cases?requiresOperator=true", admin).status()).isEqualTo(200);
        assertThat(post("/api/v1/admin/orders/o-1/refund", admin, "{}").status()).isEqualTo(200);
        assertThat(STUB.received()).extracting(DownstreamStub.Received::path).containsExactly("/api/v1/notifications",
                "/api/v1/admin/reconciliation-cases", "/api/v1/admin/orders/o-1/refund");
        assertThat(get("/api/v1/notifications", null).status()).as("no token, no routing").isEqualTo(401);
    }

    @Test
    void internalAndTokenEndpointsAreNeverRouted() {
        String token = TOKENS.admin("admin-1");
        assertThat(get("/internal/v1/products:batch?ids=1", token).status()).isEqualTo(403);
        assertThat(get("/internal/v1/products:batch?ids=1", null).status()).isEqualTo(401);
        assertThat(post("/oauth2/token", null, "grant_type=client_credentials").status()).isIn(401, 403);
        assertThat(get("/api/v1/unknown", token).status()).isEqualTo(404);
        assertThat(STUB.received()).isEmpty();
    }

    @Test
    void authRoutesAreRateLimitedPerClientAddress() {
        for (int i = 0; i < 3; i++) {
            assertThat(post("/api/v1/auth/login", null, "{}").status()).isEqualTo(200);
        }
        Response limited = post("/api/v1/auth/login", null, "{}");

        assertThat(limited.status()).isEqualTo(429);
        assertThat(Long.parseLong(limited.header("Retry-After"))).isPositive();
        assertThat(limited.header("Content-Type")).startsWith("application/problem+json");
        assertThat(limited.body()).contains("urn:problem-type:dcp:rate-limited");
        assertThat(STUB.received()).hasSize(3);
        assertThat(rateLimitFilter.fallbackActive()).isFalse();
        assertThat(redis.keys("dcp:gateway:ratelimit:auth:ip:*").collectList().block()).isNotEmpty();
    }

    @Test
    void authenticatedRoutesAreLimitedPerUserNotPerAddress() {
        get("/api/v1/orders", TOKENS.customer("user-a"));
        get("/api/v1/orders", TOKENS.customer("user-b"));
        assertThat(redis.keys("dcp:gateway:ratelimit:api:user:*").collectList().block())
                .contains("dcp:gateway:ratelimit:api:user:user-a", "dcp:gateway:ratelimit:api:user:user-b");
    }

    @Test
    void oversizedBodiesAreRefusedBeforeRouting() {
        String body = "{\"data\":\"" + "x".repeat(1_100_000) + "\"}";
        Response response = post("/api/v1/orders", TOKENS.customer("user-1"), body);
        assertThat(response.status()).isEqualTo(413);
        assertThat(STUB.received()).isEmpty();
    }

    @Test
    void unavailableServicesYieldAProblemWithoutInternals() {
        Response response = get("/api/v1/payments/p-1", TOKENS.customer("user-1"));
        assertThat(response.status()).isIn(502, 503, 504);
        assertThat(response.header("Content-Type")).startsWith("application/problem+json");
        assertThat(response.body()).doesNotContain("127.0.0.1").doesNotContain("Exception");
    }

    @Test
    void securityHeadersAreSet() {
        Response response = get("/api/v1/products", null);
        assertThat(response.header("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(response.header("X-Frame-Options")).isEqualTo("DENY");
        assertThat(response.header("Content-Security-Policy")).contains("default-src 'none'");
        assertThat(response.header("Referrer-Policy")).isEqualTo("no-referrer");
    }

    @Test
    void corsAllowsOnlyConfiguredOrigins() {
        Response allowed = options("/api/v1/orders", "Origin", ALLOWED_ORIGIN,
                "Access-Control-Request-Method", "POST");
        assertThat(allowed.status()).isEqualTo(200);
        assertThat(allowed.header("Access-Control-Allow-Origin")).isEqualTo(ALLOWED_ORIGIN);
        assertThat(allowed.header("Access-Control-Allow-Credentials")).isNull();

        Response refused = options("/api/v1/orders", "Origin", "https://evil.example",
                "Access-Control-Request-Method", "POST");
        assertThat(refused.status()).isEqualTo(403);
        assertThat(refused.header("Access-Control-Allow-Origin")).isNull();
        assertThat(STUB.received()).isEmpty();
    }

    @Test
    void actuatorExposesOnlyHealthInfoAndMetrics() {
        assertThat(get("/actuator/health", null).status()).isEqualTo(200);
        assertThat(get("/actuator/prometheus", null).body()).contains("rate_limiter_fallback_active");
        assertThat(get("/actuator/env", null).status()).isIn(401, 403, 404);
        assertThat(get("/actuator/gateway/routes", null).status()).isIn(401, 403, 404);
    }

    private static DownstreamStub.Received single() {
        assertThat(STUB.received()).hasSize(1);
        return STUB.received().get(0);
    }
}
