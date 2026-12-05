package com.dcp.identity.auth.persistence;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * Refresh-token rows. Expiry and revocation timestamps are written and compared with database
 * {@code now()} (AGENTS.md: database time is authoritative for persisted deadlines).
 */
public interface RefreshTokenRepository extends JpaRepository<RefreshToken, UUID> {

    @Modifying(flushAutomatically = true)
    @Query(value = """
            INSERT INTO refresh_tokens (id, user_id, family_id, token_hash, expires_at)
            VALUES (:id, :userId, :familyId, :tokenHash, now() + make_interval(secs => :ttlSeconds))
            """, nativeQuery = true)
    void insert(@Param("id") UUID id, @Param("userId") UUID userId, @Param("familyId") UUID familyId,
                @Param("tokenHash") String tokenHash, @Param("ttlSeconds") double ttlSeconds);

    /** Locks the row so that two concurrent refreshes of one token are serialised. */
    @Query(value = """
            SELECT id, user_id, family_id, revoked_at IS NOT NULL AS revoked,
                   replaced_by IS NOT NULL AS rotated, expires_at <= now() AS expired
              FROM refresh_tokens
             WHERE token_hash = :tokenHash
               FOR UPDATE
            """, nativeQuery = true)
    Optional<RefreshTokenState> lockByHash(@Param("tokenHash") String tokenHash);

    @Modifying(flushAutomatically = true)
    @Query(value = """
            UPDATE refresh_tokens SET revoked_at = now(), replaced_by = :replacement
             WHERE id = :id AND revoked_at IS NULL
            """, nativeQuery = true)
    int markRotated(@Param("id") UUID id, @Param("replacement") UUID replacement);

    @Modifying(flushAutomatically = true)
    @Query(value = """
            UPDATE refresh_tokens SET revoked_at = now()
             WHERE family_id = :familyId AND revoked_at IS NULL
            """, nativeQuery = true)
    int revokeFamily(@Param("familyId") UUID familyId);

    @Modifying(flushAutomatically = true)
    @Query(value = "UPDATE refresh_tokens SET revoked_at = now() WHERE user_id = :userId AND revoked_at IS NULL",
            nativeQuery = true)
    int revokeAllForUser(@Param("userId") UUID userId);

    /** Native projection of {@link #lockByHash}. */
    interface RefreshTokenState {
        UUID getId();

        UUID getUserId();

        UUID getFamilyId();

        boolean getRevoked();

        boolean getRotated();

        boolean getExpired();
    }
}
