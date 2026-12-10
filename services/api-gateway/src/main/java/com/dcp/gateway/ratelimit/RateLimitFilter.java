package com.dcp.gateway.ratelimit;

import com.dcp.gateway.config.GatewayProperties;
import com.dcp.gateway.web.EdgeHeadersWebFilter;
import com.dcp.gateway.web.ProblemResponses;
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
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * API rate limiting for routed requests (PROJECT_SPEC.md §4.1, §9.3). Auth routes are limited per
 * client IP with stricter limits; other routes per authenticated user, or per IP when anonymous.
 * When Redis fails, the local buckets take over (stricter for auth routes, normal otherwise), the
 * {@code rate_limiter_fallback_active} gauge is 1, and a warning is logged at most once a minute.
 */
public final class RateLimitFilter implements GlobalFilter, Ordered {

    private static final Logger log = LoggerFactory.getLogger(RateLimitFilter.class);
    private static final String AUTH_PREFIX = "/api/v1/auth/";

    private final RedisTokenBucket shared;
    private final LocalTokenBucket local;
    private final GatewayProperties.RateLimit limits;
    private final MeterRegistry meters;
    private final Clock clock;
    private final AtomicInteger fallbackActive = new AtomicInteger();
    private final AtomicReference<Instant> lastWarning = new AtomicReference<>(Instant.MIN);

    public RateLimitFilter(RedisTokenBucket shared, LocalTokenBucket local, GatewayProperties.RateLimit limits,
                           MeterRegistry meters, Clock clock) {
        this.shared = shared;
        this.local = local;
        this.limits = limits;
        this.meters = meters;
        this.clock = clock;
        Gauge.builder("rate_limiter_fallback_active", fallbackActive, AtomicInteger::get)
                .description("1 while the gateway rate limiter uses its local fallback instead of Redis")
                .tag("limiter", "gateway")
                .register(meters);
    }

    @Override
    public int getOrder() {
        // Early among gateway filters: refuse before any routing work or downstream call.
        return Ordered.HIGHEST_PRECEDENCE + 10;
    }

    /** The matched gateway route's id, for {@code rate_limit_rejections_total{route}} (§10). */
    private static String routeId(ServerWebExchange exchange) {
        Route route = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
        return route == null ? "unmatched" : route.getId();
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        boolean authRoute = exchange.getRequest().getPath().value().startsWith(AUTH_PREFIX);
        String clientIp = exchange.getAttributeOrDefault(EdgeHeadersWebFilter.CLIENT_IP_ATTRIBUTE, "unknown");
        Mono<String> key = authRoute
                ? Mono.just("auth:ip:" + clientIp)
                : ReactiveSecurityContextHolder.getContext()
                        .map(SecurityContext::getAuthentication)
                        .filter(JwtAuthenticationToken.class::isInstance)
                        .map(auth -> "api:user:" + auth.getName())
                        .defaultIfEmpty("api:ip:" + clientIp);
        GatewayProperties.Bucket bucket = authRoute ? limits.auth() : limits.api();
        GatewayProperties.Bucket fallback = authRoute ? limits.fallbackAuth() : limits.fallbackApi();

        return key.flatMap(k -> shared.take(k, bucket)
                        .doOnNext(ignored -> fallbackActive.set(0))
                        .onErrorResume(error -> {
                            fallbackActive.set(1);
                            warnFallback(error);
                            return Mono.fromSupplier(() -> local.take(k, fallback));
                        }))
                .flatMap(decision -> {
                    if (decision.allowed()) {
                        return chain.filter(exchange);
                    }
                    Counter.builder("rate_limit_rejections")
                            .description("Requests rejected by a rate limiter")
                            .tag("limiter", authRoute ? "gateway-auth" : "gateway-api")
                            .tag("route", routeId(exchange))
                            .tag("store", fallbackActive.get() == 1 ? "local" : "redis")
                            .register(meters).increment();
                    long retrySeconds = Math.max(1, (decision.retryAfter().toMillis() + 999) / 1000);
                    exchange.getResponse().getHeaders().set("Retry-After", Long.toString(retrySeconds));
                    return ProblemResponses.write(exchange, HttpStatus.TOO_MANY_REQUESTS, "rate-limited",
                            "Too many requests", "The rate limit for this client was exceeded. Retry later.");
                });
    }

    public boolean fallbackActive() {
        return fallbackActive.get() == 1;
    }

    private void warnFallback(Throwable failure) {
        Instant now = clock.instant();
        Instant previous = lastWarning.get();
        if (previous.plus(Duration.ofMinutes(1)).isBefore(now) && lastWarning.compareAndSet(previous, now)) {
            log.warn("Redis unavailable for gateway rate limiting; using local limits ({})",
                    failure.getClass().getSimpleName());
        }
    }
}
