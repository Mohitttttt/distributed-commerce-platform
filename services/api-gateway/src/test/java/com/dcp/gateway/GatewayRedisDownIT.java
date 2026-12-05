package com.dcp.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.dcp.gateway.ratelimit.RateLimitFilter;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Redis unavailable for the whole context (PROJECT_SPEC.md §9.3): auth routes fail closed to the
 * stricter local limit, other routes keep working under normal local limits, never unlimited.
 */
class GatewayRedisDownIT extends AbstractGatewayIT {

    private static final int CLOSED_PORT = closedPort();

    @Autowired
    private RateLimitFilter rateLimitFilter;

    @Autowired
    private MeterRegistry meters;

    @DynamicPropertySource
    static void unreachableRedis(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", () -> "127.0.0.1");
        registry.add("spring.data.redis.port", () -> CLOSED_PORT);
        registry.add("spring.data.redis.password", () -> "unused");
    }

    @Test
    void authRoutesFallBackToTheStricterLocalLimit() {
        assertThat(post("/api/v1/auth/login", null, "{}").status()).isEqualTo(200);
        assertThat(post("/api/v1/auth/login", null, "{}").status()).isEqualTo(200);
        Response limited = post("/api/v1/auth/login", null, "{}");

        assertThat(limited.status()).isEqualTo(429);
        assertThat(limited.header("Retry-After")).isNotBlank();
        assertThat(rateLimitFilter.fallbackActive()).isTrue();
        assertThat(meters.get("rate_limiter_fallback_active").tag("limiter", "gateway").gauge().value())
                .isEqualTo(1.0);
        assertThat(meters.get("rate_limit_rejections").tag("limiter", "gateway-auth").tag("store", "local")
                .counter().count()).isPositive();
    }

    @Test
    void otherRoutesKeepServingUnderLocalLimits() {
        String token = TOKENS.customer("user-1");
        for (int i = 0; i < 5; i++) {
            assertThat(get("/api/v1/orders", token).status()).isEqualTo(200);
        }
        assertThat(rateLimitFilter.fallbackActive()).isTrue();
    }
}
