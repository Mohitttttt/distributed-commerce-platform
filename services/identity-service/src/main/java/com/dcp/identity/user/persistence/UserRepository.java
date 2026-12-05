package com.dcp.identity.user.persistence;

import com.dcp.identity.user.domain.User;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface UserRepository extends JpaRepository<User, UUID> {

    Optional<User> findByEmail(String normalisedEmail);

    boolean existsByEmail(String normalisedEmail);

    /**
     * Locks the user row for the duration of a login attempt, serialising concurrent attempts on
     * one account so the failure counter and lockout are exact (PROJECT_SPEC.md §9.3).
     */
    @Query(value = "SELECT id FROM users WHERE email = :email FOR UPDATE", nativeQuery = true)
    Optional<UUID> lockByEmail(@Param("email") String normalisedEmail);

    /** Whether the account is locked right now, judged by database time. */
    @Query(value = "SELECT locked_until IS NOT NULL AND locked_until > now() FROM users WHERE id = :id",
            nativeQuery = true)
    boolean isLockedNow(@Param("id") UUID id);

    /**
     * Records one failed login atomically. When the new count reaches {@code threshold}, the
     * account is locked until {@code now() + min(base * 2^(count - threshold), max)}: 1, 2, 4 …
     * minutes up to the cap for the defaults. Returns {@code true} if this failure locked it.
     */
    @Query(value = """
            UPDATE users
               SET failed_login_count = failed_login_count + 1,
                   locked_until = CASE
                       WHEN failed_login_count + 1 >= :threshold
                       THEN now() + make_interval(secs => LEAST(
                                :baseSeconds * power(2, LEAST(failed_login_count + 1 - :threshold, 30)),
                                :maxSeconds))
                       ELSE locked_until
                   END
             WHERE id = :id
            RETURNING failed_login_count >= :threshold
            """, nativeQuery = true)
    boolean recordFailedLogin(@Param("id") UUID id, @Param("threshold") int threshold,
                              @Param("baseSeconds") double baseSeconds, @Param("maxSeconds") double maxSeconds);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = "UPDATE users SET failed_login_count = 0, locked_until = NULL WHERE id = :id",
            nativeQuery = true)
    int resetFailedLogins(@Param("id") UUID id);
}
