package com.dcp.identity.throttle;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Per-instance sliding-window limiter used while Redis is unavailable (PROJECT_SPEC.md §9.3). Its
 * memory is bounded: when {@code maxTrackedKeys} is reached it first drops idle keys, and if that is
 * not enough it rejects new keys (fail closed) rather than growing or disabling the limit.
 *
 * <p>Admission, eviction and recording an attempt happen under one lock, so the table can never
 * exceed its bound and a key's window is never replaced while in use. Each window holds at most
 * {@code limit} timestamps. The lock is only taken during a Redis outage.
 */
public final class LocalSlidingWindowLimiter {

    private final Clock clock;
    private final int maxTrackedKeys;
    private final Map<String, Deque<Instant>> windows = new HashMap<>();

    public LocalSlidingWindowLimiter(Clock clock, int maxTrackedKeys) {
        this.clock = clock;
        this.maxTrackedKeys = maxTrackedKeys;
    }

    public synchronized ThrottleDecision tryAcquire(String key, int limit, Duration window) {
        Instant now = clock.instant();
        Instant horizon = now.minus(window);
        Deque<Instant> attempts = windows.get(key);
        if (attempts == null) {
            if (windows.size() >= maxTrackedKeys) {
                evictIdle(horizon);
            }
            if (windows.size() >= maxTrackedKeys) {
                return ThrottleDecision.rejected(window);
            }
            attempts = new ArrayDeque<>();
            windows.put(key, attempts);
        }
        while (!attempts.isEmpty() && !attempts.peekFirst().isAfter(horizon)) {
            attempts.pollFirst();
        }
        if (attempts.size() >= limit) {
            return ThrottleDecision.rejected(Duration.between(horizon, attempts.peekFirst()));
        }
        attempts.addLast(now);
        return ThrottleDecision.ALLOWED;
    }

    synchronized int trackedKeys() {
        return windows.size();
    }

    private void evictIdle(Instant horizon) {
        Iterator<Map.Entry<String, Deque<Instant>>> it = windows.entrySet().iterator();
        while (it.hasNext()) {
            Instant last = it.next().getValue().peekLast();
            if (last == null || !last.isAfter(horizon)) {
                it.remove();
            }
        }
    }
}
