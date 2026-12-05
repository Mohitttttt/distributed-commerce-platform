package com.dcp.identity;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/** PostgreSQL account lockout (PROJECT_SPEC.md §9.3): 5 failures, exponential, reset on success. */
class AccountLockoutIT extends IdentityIntegrationTest {

    private static final String WRONG = "Wrong-Password-0000";

    @Test
    void fiveFailuresLockTheAccountForOneMinuteEvenWithTheRightPassword() {
        String email = uniqueEmail();
        registerAndLogin(email);
        UUID userId = userId(email);

        for (int i = 0; i < 4; i++) {
            login(email, WRONG).assertStatus(401);
        }
        assertThat(lockedFor(userId)).isNull();
        login(email, WRONG).assertStatus(401);

        assertThat(failedCount(userId)).isEqualTo(5);
        assertThat(lockedFor(userId)).isCloseTo(Duration.ofMinutes(1), Duration.ofSeconds(5));
        Http.Response locked = login(email, GOOD_PASSWORD).assertStatus(401);
        assertThat(locked.text("type")).isEqualTo("urn:problem-type:dcp:invalid-credentials");
        // Attempts while locked do not extend the lock or count as failures.
        login(email, WRONG).assertStatus(401);
        assertThat(failedCount(userId)).isEqualTo(5);
    }

    @Test
    void lockoutDoublesAfterEachFurtherFailureUpToTheCap() {
        String email = uniqueEmail();
        registerAndLogin(email);
        UUID userId = userId(email);
        for (int i = 0; i < 5; i++) {
            login(email, WRONG).assertStatus(401);
        }
        long[] expectedMinutes = {2, 4, 8, 16, 30, 30};
        for (long minutes : expectedMinutes) {
            expireLock(userId);
            login(email, WRONG).assertStatus(401);
            assertThat(lockedFor(userId)).isCloseTo(Duration.ofMinutes(minutes), Duration.ofSeconds(5));
        }
    }

    @Test
    void successAfterTheLockExpiresResetsTheCounter() {
        String email = uniqueEmail();
        registerAndLogin(email);
        UUID userId = userId(email);
        for (int i = 0; i < 5; i++) {
            login(email, WRONG).assertStatus(401);
        }
        expireLock(userId);

        login(email, GOOD_PASSWORD).assertStatus(200);

        assertThat(failedCount(userId)).isZero();
        assertThat(jdbc.queryForObject("SELECT locked_until FROM users WHERE id = ?", Instant.class, userId)).isNull();
    }

    /** Concurrent failures are serialised by the row lock, so the counter is exact. */
    @Test
    void concurrentFailuresCannotOvershootOrRaceTheLockout() throws Exception {
        String email = uniqueEmail();
        registerAndLogin(email);
        UUID userId = userId(email);
        int attempts = 12;
        ExecutorService pool = Executors.newFixedThreadPool(attempts);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Integer>> results = new ArrayList<>();
            for (int i = 0; i < attempts; i++) {
                Http client = http.withClientIp(nextClientIp());
                results.add(pool.submit(() -> {
                    start.await();
                    return client.post("/api/v1/auth/login", Http.json("email", email, "password", WRONG)).status();
                }));
            }
            start.countDown();
            for (Future<Integer> result : results) {
                assertThat(result.get()).isEqualTo(401);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(failedCount(userId)).isEqualTo(5);
        assertThat(lockedFor(userId)).isCloseTo(Duration.ofMinutes(1), Duration.ofSeconds(10));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM login_attempts WHERE user_id = ? AND outcome = 'LOCKED'",
                Long.class, userId)).isEqualTo(attempts - 5);
    }

    private Http.Response login(String email, String password) {
        return http.post("/api/v1/auth/login", Http.json("email", email, "password", password));
    }

    private UUID userId(String email) {
        return jdbc.queryForObject("SELECT id FROM users WHERE email = ?", UUID.class, email);
    }

    private int failedCount(UUID userId) {
        return jdbc.queryForObject("SELECT failed_login_count FROM users WHERE id = ?", Integer.class, userId);
    }

    /** Remaining lock measured in database time; {@code null} when not locked. */
    private Duration lockedFor(UUID userId) {
        Double seconds = jdbc.queryForObject(
                "SELECT EXTRACT(EPOCH FROM (locked_until - now()))::float8 FROM users WHERE id = ?", Double.class,
                userId);
        return seconds == null ? null : Duration.ofMillis(Math.round(seconds * 1000));
    }

    /** Makes the lock due relative to database now(), never by sleeping (AGENTS.md §7). */
    private void expireLock(UUID userId) {
        jdbc.update("UPDATE users SET locked_until = now() - interval '1 second' WHERE id = ?", userId);
    }
}
