package com.dcp.gateway.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import com.dcp.gateway.config.GatewayProperties;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class LocalTokenBucketTest {

    private static final GatewayProperties.Bucket TWO_PER_SECOND = new GatewayProperties.Bucket(2, 2.0);
    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-06T10:00:00Z"));

    @Test
    void allowsABurstUpToCapacityThenRefusesWithRetryAfter() {
        LocalTokenBucket bucket = new LocalTokenBucket(clock, 100);
        assertThat(bucket.take("k", TWO_PER_SECOND).allowed()).isTrue();
        assertThat(bucket.take("k", TWO_PER_SECOND).allowed()).isTrue();

        RateDecision refused = bucket.take("k", TWO_PER_SECOND);
        assertThat(refused.allowed()).isFalse();
        assertThat(refused.retryAfter()).isEqualTo(Duration.ofSeconds(1));
    }

    @Test
    void refillsOverTimeButNeverBeyondCapacity() {
        LocalTokenBucket bucket = new LocalTokenBucket(clock, 100);
        bucket.take("k", TWO_PER_SECOND);
        bucket.take("k", TWO_PER_SECOND);
        clock.advance(Duration.ofMillis(500));
        assertThat(bucket.take("k", TWO_PER_SECOND).allowed()).isTrue();
        assertThat(bucket.take("k", TWO_PER_SECOND).allowed()).isFalse();

        clock.advance(Duration.ofHours(1));
        assertThat(bucket.take("k", TWO_PER_SECOND).allowed()).isTrue();
        assertThat(bucket.take("k", TWO_PER_SECOND).allowed()).isTrue();
        assertThat(bucket.take("k", TWO_PER_SECOND).allowed()).isFalse();
    }

    @Test
    void boundedTablesEvictFullBucketsAndOtherwiseFailClosed() {
        LocalTokenBucket bucket = new LocalTokenBucket(clock, 2);
        bucket.take("a", TWO_PER_SECOND);
        bucket.take("b", TWO_PER_SECOND);
        assertThat(bucket.take("c", TWO_PER_SECOND).allowed()).isFalse();

        clock.advance(Duration.ofSeconds(5));
        assertThat(bucket.take("c", TWO_PER_SECOND).allowed()).isTrue();
    }

    /** Auth (strict) and API (generous) buckets share one table; eviction must respect each one's limits. */
    private static final GatewayProperties.Bucket AUTH = new GatewayProperties.Bucket(2, 0.1);
    private static final GatewayProperties.Bucket API = new GatewayProperties.Bucket(100, 50.0);

    @Test
    void evictionTriggeredByAnAuthRequestKeepsAuthHistoryAndDropsOnlyFullApiBuckets() {
        LocalTokenBucket bucket = new LocalTokenBucket(clock, 2);
        bucket.take("auth:ip:1", AUTH);
        bucket.take("api:user:1", API);
        clock.advance(Duration.ofMillis(100)); // API bucket refills to full; auth bucket does not

        assertThat(bucket.take("auth:ip:2", AUTH).allowed()).isTrue();

        assertThat(bucket.trackedKeys()).isEqualTo(2);
        // auth:ip:1 kept its history: one token left, then refused.
        assertThat(bucket.take("auth:ip:1", AUTH).allowed()).isTrue();
        assertThat(bucket.take("auth:ip:1", AUTH).allowed()).isFalse();
    }

    @Test
    void evictionTriggeredByAnApiRequestNeverRefillsAuthBucketsAtApiRates() {
        LocalTokenBucket bucket = new LocalTokenBucket(clock, 2);
        bucket.take("auth:ip:1", AUTH);
        bucket.take("api:user:1", API);
        clock.advance(Duration.ofMillis(100));

        assertThat(bucket.take("api:user:2", API).allowed()).isTrue();

        // Under API settings the auth bucket would have refilled to 6 tokens; under its own it has 1.
        assertThat(bucket.take("auth:ip:1", AUTH).allowed()).isTrue();
        assertThat(bucket.take("auth:ip:1", AUTH).allowed()).isFalse();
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
