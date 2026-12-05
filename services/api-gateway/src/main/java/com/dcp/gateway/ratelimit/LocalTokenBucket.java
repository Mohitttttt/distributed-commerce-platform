package com.dcp.gateway.ratelimit;

import com.dcp.gateway.config.GatewayProperties;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Per-instance token buckets used while Redis is unavailable (PROJECT_SPEC.md §9.3). Bounded:
 * when {@code maxKeys} are tracked, buckets that have refilled completely are dropped (they carry
 * no state); if none can be dropped, unknown keys are refused (fail closed), never let through.
 *
 * <p>Admission, eviction and the token update for a request happen under one lock, so the table
 * can never exceed {@code maxKeys} and a key's state is never replaced while in use. The critical
 * section is a few arithmetic operations and is only taken during a Redis outage. Each bucket keeps
 * its own capacity and refill rate, so auth and API buckets sharing the table are never refilled
 * or evicted under each other's settings.
 */
public final class LocalTokenBucket {

    private final Clock clock;
    private final int maxKeys;
    private final Map<String, State> buckets = new HashMap<>();

    public LocalTokenBucket(Clock clock, int maxKeys) {
        this.clock = clock;
        this.maxKeys = maxKeys;
    }

    public synchronized RateDecision take(String key, GatewayProperties.Bucket bucket) {
        long now = clock.millis();
        double perMillisecond = bucket.refillPerSecond() / 1000.0;
        State state = buckets.get(key);
        if (state == null) {
            if (buckets.size() >= maxKeys) {
                evictFull(now);
            }
            if (buckets.size() >= maxKeys) {
                return RateDecision.refused(Duration.ofMillis((long) Math.ceil(1 / perMillisecond)));
            }
            state = new State(bucket.capacity(), perMillisecond, now);
            buckets.put(key, state);
        }
        state.refill(now);
        if (state.tokens >= 1) {
            state.tokens -= 1;
            return RateDecision.ALLOWED;
        }
        return RateDecision.refused(Duration.ofMillis((long) Math.ceil((1 - state.tokens) / state.perMillisecond)));
    }

    synchronized int trackedKeys() {
        return buckets.size();
    }

    /** Drops buckets that are full under their own settings: they carry no rate-limit history. */
    private void evictFull(long now) {
        Iterator<Map.Entry<String, State>> it = buckets.entrySet().iterator();
        while (it.hasNext()) {
            State state = it.next().getValue();
            state.refill(now);
            if (state.tokens >= state.capacity) {
                it.remove();
            }
        }
    }

    /** One bucket, with the limits it was created under (a key always maps to one bucket kind). */
    private static final class State {
        private final int capacity;
        private final double perMillisecond;
        private double tokens;
        private long updatedAt;

        State(int capacity, double perMillisecond, long updatedAt) {
            this.capacity = capacity;
            this.perMillisecond = perMillisecond;
            this.tokens = capacity;
            this.updatedAt = updatedAt;
        }

        void refill(long now) {
            tokens = Math.min(capacity, tokens + Math.max(0, now - updatedAt) * perMillisecond);
            updatedAt = now;
        }
    }
}
