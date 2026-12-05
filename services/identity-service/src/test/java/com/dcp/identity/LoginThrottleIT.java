package com.dcp.identity;

import static org.assertj.core.api.Assertions.assertThat;

import com.dcp.identity.throttle.LoginThrottle;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.TestPropertySource;

/**
 * Login IP throttling against the real Valkey (PROJECT_SPEC.md §9.3). Also proves that Spring Data
 * Redis / Lettuce work with Valkey, including authentication and Lua (ADR-0001).
 */
@TestPropertySource(properties = {
        "dcp.identity.throttle.limit=3",
        "dcp.identity.throttle.window=1m",
        "dcp.identity.throttle.fallback-limit=2"
})
class LoginThrottleIT extends IdentityIntegrationTest {

    @Autowired
    private StringRedisTemplate redis;

    @Autowired
    private LoginThrottle throttle;

    @Test
    void theFourthLoginFromOneAddressWithinTheWindowIsRejected() {
        String email = uniqueEmail();
        http.post("/api/v1/auth/register", Http.json("email", email, "password", GOOD_PASSWORD)).assertStatus(202);
        for (int i = 0; i < 3; i++) {
            http.post("/api/v1/auth/login", Http.json("email", email, "password", "Wrong-Password-0000"))
                    .assertStatus(401);
        }

        Http.Response throttled = http.post("/api/v1/auth/login",
                Http.json("email", email, "password", GOOD_PASSWORD)).assertStatus(429);

        assertThat(throttled.header("Retry-After")).matches("[1-9][0-9]*");
        assertThat(Long.parseLong(throttled.header("Retry-After"))).isBetween(1L, 60L);
        assertThat(throttled.header("Content-Type")).startsWith("application/problem+json");
        assertThat(throttled.text("type")).isEqualTo("urn:problem-type:dcp:rate-limited");
        assertThat(throttle.fallbackActive()).isFalse();
        assertThat(redis.keys("dcp:identity:throttle:login:*")).isNotEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM login_attempts WHERE outcome = 'THROTTLED'",
                Long.class)).isPositive();

        // Another address has its own budget.
        http.withClientIp(nextClientIp())
                .post("/api/v1/auth/login", Http.json("email", email, "password", GOOD_PASSWORD)).assertStatus(200);
    }

    @Test
    void theTokenEndpointIsThrottledToo() {
        String form = "grant_type=client_credentials&audience=catalog-service";
        for (int i = 0; i < 3; i++) {
            http.tokenRequest("order-service", "wrong-secret-wrong-secret-0000", form).assertStatus(401);
        }
        Http.Response throttled = http.tokenRequest("order-service", ORDER_CLIENT_SECRET, form).assertStatus(429);
        assertThat(throttled.text("error")).isEqualTo("slow_down");
        assertThat(throttled.header("Retry-After")).isNotBlank();
    }
}
