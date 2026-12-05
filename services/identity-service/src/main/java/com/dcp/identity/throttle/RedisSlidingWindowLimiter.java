package com.dcp.identity.throttle;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

/**
 * Sliding-window limiter shared by every Identity instance (PROJECT_SPEC.md §9.3). One sorted set
 * per key holds the attempt timestamps; a Lua script trims, counts and records atomically, using
 * the server's {@code TIME} so instances with skewed clocks agree.
 */
public final class RedisSlidingWindowLimiter {

    private static final String SCRIPT = """
            local key = KEYS[1]
            local limit = tonumber(ARGV[1])
            local window = tonumber(ARGV[2])
            local t = redis.call('TIME')
            local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
            redis.call('ZREMRANGEBYSCORE', key, '-inf', now - window)
            if redis.call('ZCARD', key) >= limit then
              local oldest = redis.call('ZRANGE', key, 0, 0, 'WITHSCORES')
              return window - (now - tonumber(oldest[2]))
            end
            redis.call('ZADD', key, now, ARGV[3])
            redis.call('PEXPIRE', key, window)
            return -1
            """;

    private final StringRedisTemplate redis;
    private final DefaultRedisScript<Long> script = new DefaultRedisScript<>(SCRIPT, Long.class);
    private final String keyPrefix;

    public RedisSlidingWindowLimiter(StringRedisTemplate redis, String keyPrefix) {
        this.redis = redis;
        this.keyPrefix = keyPrefix;
    }

    /** @throws org.springframework.dao.DataAccessException when Redis cannot be reached */
    public ThrottleDecision tryAcquire(String key, int limit, Duration window) {
        Long result = redis.execute(script, List.of(keyPrefix + key),
                Integer.toString(limit), Long.toString(window.toMillis()), UUID.randomUUID().toString());
        if (result == null || result < 0) {
            return ThrottleDecision.ALLOWED;
        }
        return ThrottleDecision.rejected(Duration.ofMillis(result));
    }
}
