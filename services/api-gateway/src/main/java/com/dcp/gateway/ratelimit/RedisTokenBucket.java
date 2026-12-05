package com.dcp.gateway.ratelimit;

import com.dcp.gateway.config.GatewayProperties;
import java.time.Duration;
import java.util.List;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import reactor.core.publisher.Mono;

/**
 * Token buckets shared by all gateway instances (PROJECT_SPEC.md §4.1). The Lua script refills,
 * takes a token and stores the state atomically, timed by the server's {@code TIME}.
 */
public final class RedisTokenBucket {

    private static final String SCRIPT = """
            local key = KEYS[1]
            local capacity = tonumber(ARGV[1])
            local per_ms = tonumber(ARGV[2])
            local t = redis.call('TIME')
            local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
            local state = redis.call('HMGET', key, 'tokens', 'ts')
            local tokens = tonumber(state[1])
            local ts = tonumber(state[2])
            if tokens == nil or ts == nil then
              tokens = capacity
              ts = now
            end
            tokens = math.min(capacity, tokens + math.max(0, now - ts) * per_ms)
            local allowed = 0
            local retry = 0
            if tokens >= 1 then
              tokens = tokens - 1
              allowed = 1
            else
              retry = math.ceil((1 - tokens) / per_ms)
            end
            redis.call('HSET', key, 'tokens', tostring(tokens), 'ts', tostring(now))
            redis.call('PEXPIRE', key, math.ceil(capacity / per_ms) + 1000)
            return {allowed, retry}
            """;

    private final ReactiveStringRedisTemplate redis;
    private final RedisScript<List> script = RedisScript.of(SCRIPT, List.class);
    private final String keyPrefix;
    private final Duration timeout;

    public RedisTokenBucket(ReactiveStringRedisTemplate redis, String keyPrefix, Duration timeout) {
        this.redis = redis;
        this.keyPrefix = keyPrefix;
        this.timeout = timeout;
    }

    /** Errors (Redis down, timeout) propagate so the caller can fall back. */
    public Mono<RateDecision> take(String key, GatewayProperties.Bucket bucket) {
        double perMillisecond = bucket.refillPerSecond() / 1000.0;
        return redis.execute(script, List.of(keyPrefix + key),
                        List.of(Integer.toString(bucket.capacity()), Double.toString(perMillisecond)))
                .next()
                .switchIfEmpty(Mono.error(() -> new IllegalStateException("Empty rate-limit script result")))
                .timeout(timeout)
                .map(result -> {
                    List<?> values = (List<?>) result;
                    long allowed = ((Number) values.get(0)).longValue();
                    long retryMillis = ((Number) values.get(1)).longValue();
                    return allowed == 1 ? RateDecision.ALLOWED : RateDecision.refused(Duration.ofMillis(retryMillis));
                });
    }
}
