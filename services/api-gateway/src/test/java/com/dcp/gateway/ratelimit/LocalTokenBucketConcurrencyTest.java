package com.dcp.gateway.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import com.dcp.gateway.config.GatewayProperties;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/** The fallback limiter's bounds hold under concurrent requests (no refill: fixed clock). */
class LocalTokenBucketConcurrencyTest {

    private static final int THREADS = 64;
    private static final GatewayProperties.Bucket FIVE = new GatewayProperties.Bucket(5, 1.0);
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-06T10:00:00Z"), ZoneOffset.UTC);

    @Test
    void concurrentNewKeysNeverExceedTheTableBound() throws Exception {
        LocalTokenBucket bucket = new LocalTokenBucket(clock, 10);
        List<Boolean> results = race(i -> () -> bucket.take("key-" + i, FIVE).allowed());

        assertThat(results.stream().filter(allowed -> allowed).count()).isEqualTo(10);
        assertThat(bucket.trackedKeys()).isEqualTo(10);
    }

    @Test
    void oneKeyGetsExactlyItsCapacityUnderContention() throws Exception {
        LocalTokenBucket bucket = new LocalTokenBucket(clock, 10);
        List<Boolean> results = race(i -> () -> bucket.take("hot", FIVE).allowed());

        assertThat(results.stream().filter(allowed -> allowed).count()).isEqualTo(5);
    }

    @Test
    void evictionNeverResetsAKeyThatIsInUse() throws Exception {
        LocalTokenBucket bucket = new LocalTokenBucket(Clock.fixed(Instant.parse("2026-12-06T10:00:00Z"),
                ZoneOffset.UTC), 2);
        for (int i = 0; i < 3; i++) {
            bucket.take("hot", FIVE);
        }
        // Half the threads hit "hot" (2 tokens left); the other half bring new keys, forcing eviction
        // attempts on a full table. "hot" is not full, so it must keep its history.
        List<Boolean> hot = new ArrayList<>();
        List<Boolean> results = race(i -> () -> i % 2 == 0 ? bucket.take("hot", FIVE).allowed()
                : bucket.take("new-" + i, FIVE).allowed());
        for (int i = 0; i < results.size(); i += 2) {
            hot.add(results.get(i));
        }

        assertThat(hot.stream().filter(allowed -> allowed).count()).isEqualTo(2);
        assertThat(bucket.trackedKeys()).isLessThanOrEqualTo(2);
    }

    private static List<Boolean> race(java.util.function.IntFunction<Callable<Boolean>> task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Boolean>> futures = new ArrayList<>();
            for (int i = 0; i < THREADS; i++) {
                Callable<Boolean> work = task.apply(i);
                futures.add(pool.submit(() -> {
                    start.await();
                    return work.call();
                }));
            }
            start.countDown();
            List<Boolean> results = new ArrayList<>();
            for (Future<Boolean> future : futures) {
                results.add(future.get());
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }
}
