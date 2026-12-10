package com.dcp.identity.throttle;

import com.dcp.identity.config.IdentityProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Login IP throttling (PROJECT_SPEC.md §9.3): the shared Redis window is authoritative; when Redis
 * fails, a stricter per-instance window takes over. The limit is never disabled. While the
 * fallback is in use, {@code rate_limiter_fallback_active} is 1 and a warning is logged (at most
 * once a minute, so an outage does not flood the logs).
 */
public final class LoginThrottle {

    private static final Logger log = LoggerFactory.getLogger(LoginThrottle.class);
    private static final Duration WARNING_INTERVAL = Duration.ofMinutes(1);

    private final RedisSlidingWindowLimiter shared;
    private final LocalSlidingWindowLimiter local;
    private final IdentityProperties.Throttle limits;
    private final Clock clock;
    private final AtomicInteger fallbackActive = new AtomicInteger();
    private final AtomicReference<Instant> lastWarning = new AtomicReference<>(Instant.MIN);
    private final MeterRegistry meters;

    public LoginThrottle(RedisSlidingWindowLimiter shared, LocalSlidingWindowLimiter local,
                         IdentityProperties.Throttle limits, Clock clock, MeterRegistry meters) {
        this.shared = shared;
        this.local = local;
        this.limits = limits;
        this.clock = clock;
        this.meters = meters;
        Gauge.builder("rate_limiter_fallback_active", fallbackActive, AtomicInteger::get)
                .description("1 while Identity's login throttle uses its local fallback instead of Redis")
                .tag("limiter", "login")
                .register(meters);
    }

    /** {@code scope} separates independent budgets, e.g. {@code login} and {@code token}. */
    public ThrottleDecision check(String scope, String clientIp) {
        String key = scope + ":" + clientIp;
        ThrottleDecision decision;
        try {
            decision = shared.tryAcquire(key, limits.limit(), limits.window());
            fallbackActive.set(0);
        } catch (RuntimeException redisFailure) {
            fallbackActive.set(1);
            warnFallback(redisFailure);
            decision = local.tryAcquire(key, limits.fallbackLimit(), limits.fallbackWindow());
        }
        if (!decision.allowed()) {
            Counter.builder("rate_limit_rejections")
                    .description("Requests rejected by a rate limiter")
                    .tag("limiter", scope)
                    .tag("route", scope)
                    .tag("store", fallbackActive.get() == 1 ? "local" : "redis")
                    .register(meters)
                    .increment();
        }
        return decision;
    }

    public boolean fallbackActive() {
        return fallbackActive.get() == 1;
    }

    private void warnFallback(RuntimeException failure) {
        Instant now = clock.instant();
        Instant previous = lastWarning.get();
        if (previous.plus(WARNING_INTERVAL).isBefore(now) && lastWarning.compareAndSet(previous, now)) {
            log.warn("Redis unavailable for login throttling; using the stricter local limiter ({})",
                    failure.getClass().getSimpleName());
        }
    }
}
