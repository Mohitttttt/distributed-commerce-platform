package com.dcp.identity.throttle;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.IntFunction;
import org.junit.jupiter.api.Test;

/** The fallback limiter's bounds hold under concurrent requests (fixed clock: nothing expires). */
class LocalSlidingWindowLimiterConcurrencyTest {

    private static final int THREADS = 64;
    private static final Duration WINDOW = Duration.ofMinutes(1);
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-06T10:00:00Z"), ZoneOffset.UTC);

    @Test
    void concurrentNewKeysNeverExceedTheTableBound() throws Exception {
        LocalSlidingWindowLimiter limiter = new LocalSlidingWindowLimiter(clock, 10);
        List<Boolean> results = race(i -> () -> limiter.tryAcquire("ip-" + i, 5, WINDOW).allowed());

        assertThat(results.stream().filter(allowed -> allowed).count()).isEqualTo(10);
        assertThat(limiter.trackedKeys()).isEqualTo(10);
    }

    @Test
    void oneKeyGetsExactlyItsLimitUnderContention() throws Exception {
        LocalSlidingWindowLimiter limiter = new LocalSlidingWindowLimiter(clock, 10);
        List<Boolean> results = race(i -> () -> limiter.tryAcquire("ip", 5, WINDOW).allowed());

        assertThat(results.stream().filter(allowed -> allowed).count()).isEqualTo(5);
    }

    @Test
    void evictionNeverResetsAKeyThatIsInUse() throws Exception {
        LocalSlidingWindowLimiter limiter = new LocalSlidingWindowLimiter(clock, 2);
        for (int i = 0; i < 3; i++) {
            limiter.tryAcquire("hot", 5, WINDOW);
        }
        List<Boolean> results = race(i -> () -> i % 2 == 0 ? limiter.tryAcquire("hot", 5, WINDOW).allowed()
                : limiter.tryAcquire("new-" + i, 5, WINDOW).allowed());
        long hotAllowed = 0;
        for (int i = 0; i < results.size(); i += 2) {
            hotAllowed += results.get(i) ? 1 : 0;
        }

        assertThat(hotAllowed).isEqualTo(2);
        assertThat(limiter.trackedKeys()).isLessThanOrEqualTo(2);
    }

    private static List<Boolean> race(IntFunction<Callable<Boolean>> task) throws Exception {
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
