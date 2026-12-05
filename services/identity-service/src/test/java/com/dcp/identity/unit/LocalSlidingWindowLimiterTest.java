package com.dcp.identity.unit;

import static org.assertj.core.api.Assertions.assertThat;

import com.dcp.identity.throttle.LocalSlidingWindowLimiter;
import com.dcp.identity.throttle.ThrottleDecision;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class LocalSlidingWindowLimiterTest {

    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-06T10:00:00Z"));
    private static final Duration WINDOW = Duration.ofMinutes(1);

    @Test
    void allowsUpToTheLimitWithinTheWindowThenRejectsWithRetryAfter() {
        LocalSlidingWindowLimiter limiter = new LocalSlidingWindowLimiter(clock, 100);
        assertThat(limiter.tryAcquire("ip", 2, WINDOW).allowed()).isTrue();
        clock.advance(Duration.ofSeconds(20));
        assertThat(limiter.tryAcquire("ip", 2, WINDOW).allowed()).isTrue();

        ThrottleDecision rejected = limiter.tryAcquire("ip", 2, WINDOW);
        assertThat(rejected.allowed()).isFalse();
        assertThat(rejected.retryAfter()).isEqualTo(Duration.ofSeconds(40));
    }

    @Test
    void theWindowSlides() {
        LocalSlidingWindowLimiter limiter = new LocalSlidingWindowLimiter(clock, 100);
        limiter.tryAcquire("ip", 1, WINDOW);
        assertThat(limiter.tryAcquire("ip", 1, WINDOW).allowed()).isFalse();
        clock.advance(WINDOW.plusMillis(1));
        assertThat(limiter.tryAcquire("ip", 1, WINDOW).allowed()).isTrue();
    }

    @Test
    void keysAreIndependent() {
        LocalSlidingWindowLimiter limiter = new LocalSlidingWindowLimiter(clock, 100);
        limiter.tryAcquire("a", 1, WINDOW);
        assertThat(limiter.tryAcquire("b", 1, WINDOW).allowed()).isTrue();
    }

    @Test
    void memoryIsBoundedAndFullTablesFailClosed() {
        LocalSlidingWindowLimiter limiter = new LocalSlidingWindowLimiter(clock, 2);
        assertThat(limiter.tryAcquire("a", 5, WINDOW).allowed()).isTrue();
        assertThat(limiter.tryAcquire("b", 5, WINDOW).allowed()).isTrue();
        // Table full of active keys: a new key is refused rather than tracked or let through.
        assertThat(limiter.tryAcquire("c", 5, WINDOW).allowed()).isFalse();
        // Once the old keys are idle they are evicted and new keys are tracked again.
        clock.advance(WINDOW.plusSeconds(1));
        assertThat(limiter.tryAcquire("c", 5, WINDOW).allowed()).isTrue();
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
