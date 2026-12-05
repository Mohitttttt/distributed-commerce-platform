package com.dcp.gateway.config;

import com.dcp.gateway.ratelimit.LocalTokenBucket;
import com.dcp.gateway.ratelimit.RateLimitFilter;
import com.dcp.gateway.ratelimit.RedisTokenBucket;
import com.dcp.gateway.web.EdgeHeadersWebFilter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;

@Configuration(proxyBeanMethods = false)
public class GatewayConfig {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    EdgeHeadersWebFilter edgeHeadersWebFilter() {
        return new EdgeHeadersWebFilter();
    }

    @Bean
    RateLimitFilter rateLimitFilter(ReactiveStringRedisTemplate redis, GatewayProperties properties,
                                    MeterRegistry meters, Clock clock) {
        return new RateLimitFilter(
                new RedisTokenBucket(redis, "dcp:gateway:ratelimit:", Duration.ofMillis(500)),
                new LocalTokenBucket(clock, properties.rateLimit().fallbackMaxTrackedKeys()),
                properties.rateLimit(), meters, clock);
    }
}
