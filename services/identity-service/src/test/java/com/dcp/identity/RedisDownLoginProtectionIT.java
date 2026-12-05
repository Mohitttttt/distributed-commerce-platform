package com.dcp.identity;

import static org.assertj.core.api.Assertions.assertThat;

import com.dcp.identity.throttle.LoginThrottle;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

/**
 * Phase 1 exit criterion: login protection with Redis unavailable (PROJECT_SPEC.md §9.3). Redis
 * points at a closed port for the whole context, so every throttle call fails; the stricter local
 * limiter must take over (never "unlimited"), the fallback gauge must report it, and the PostgreSQL
 * lockout must keep working because it never depended on Redis.
 */
@TestPropertySource(properties = {
        "dcp.identity.throttle.limit=20",
        "dcp.identity.throttle.fallback-limit=3",
        "dcp.identity.throttle.fallback-window=1m"
})
class RedisDownLoginProtectionIT extends AbstractIdentityIT {

    private static final int CLOSED_PORT = closedPort();

    @Autowired
    private LoginThrottle throttle;

    @Autowired
    private MeterRegistry meters;

    @DynamicPropertySource
    static void unreachableRedis(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", () -> "127.0.0.1");
        registry.add("spring.data.redis.port", () -> CLOSED_PORT);
        registry.add("spring.data.redis.password", () -> "unused");
    }

    @Test
    void theLocalFallbackLimiterTakesOverWithItsStricterLimit() {
        String email = uniqueEmail();
        http.post("/api/v1/auth/register", Http.json("email", email, "password", GOOD_PASSWORD)).assertStatus(202);

        for (int i = 0; i < 2; i++) {
            http.post("/api/v1/auth/login", Http.json("email", email, "password", "Wrong-Password-0000"))
                    .assertStatus(401);
        }
        // Register consumed the "register" budget, not the login one: 3 logins allowed, the 4th refused.
        http.post("/api/v1/auth/login", Http.json("email", email, "password", GOOD_PASSWORD)).assertStatus(200);
        Http.Response throttled = http.post("/api/v1/auth/login",
                Http.json("email", email, "password", GOOD_PASSWORD)).assertStatus(429);

        assertThat(throttled.header("Retry-After")).isNotBlank();
        assertThat(throttle.fallbackActive()).isTrue();
        assertThat(meters.get("rate_limiter_fallback_active").tag("limiter", "login").gauge().value()).isEqualTo(1.0);
        assertThat(meters.get("rate_limit_rejections").tag("limiter", "login").tag("store", "local").counter().count())
                .isPositive();
    }

    @Test
    void accountLockoutStillWorksWithoutRedis() {
        String email = uniqueEmail();
        http.post("/api/v1/auth/register", Http.json("email", email, "password", GOOD_PASSWORD)).assertStatus(202);
        UUID userId = jdbc.queryForObject("SELECT id FROM users WHERE email = ?", UUID.class, email);

        // A distinct address per attempt keeps the IP limiter out of the way: only the lockout acts.
        for (int i = 0; i < 5; i++) {
            http.withClientIp(nextClientIp())
                    .post("/api/v1/auth/login", Http.json("email", email, "password", "Wrong-Password-0000"))
                    .assertStatus(401);
        }
        http.withClientIp(nextClientIp())
                .post("/api/v1/auth/login", Http.json("email", email, "password", GOOD_PASSWORD)).assertStatus(401);

        assertThat(jdbc.queryForObject("SELECT locked_until > now() FROM users WHERE id = ?", Boolean.class, userId))
                .isTrue();
    }

    private static int closedPort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
