package com.dcp.identity.auth.application;

import com.dcp.identity.auth.persistence.RefreshTokenRepository;
import com.dcp.identity.auth.persistence.RefreshTokenRepository.RefreshTokenState;
import com.dcp.identity.config.IdentityProperties;
import com.dcp.identity.token.application.TokenIssuer;
import com.dcp.identity.user.domain.Role;
import com.dcp.identity.user.domain.User;
import com.dcp.identity.user.persistence.UserRepository;
import com.dcp.web.id.UuidV7;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Refresh-token sessions (PROJECT_SPEC.md §4.2): every refresh rotates the token; presenting an
 * already-rotated token is treated as theft and revokes the whole family, so both the attacker's
 * and the victim's copies stop working.
 */
@Service
public class SessionService {

    private static final Logger log = LoggerFactory.getLogger(SessionService.class);

    private final RefreshTokenRepository refreshTokens;
    private final UserRepository users;
    private final TokenIssuer tokenIssuer;
    private final IdentityProperties properties;
    private final Clock clock;
    private final MeterRegistry meters;

    public SessionService(RefreshTokenRepository refreshTokens, UserRepository users, TokenIssuer tokenIssuer,
                          IdentityProperties properties, Clock clock, MeterRegistry meters) {
        this.refreshTokens = refreshTokens;
        this.users = users;
        this.tokenIssuer = tokenIssuer;
        this.properties = properties;
        this.clock = clock;
        this.meters = meters;
    }

    /** Starts a new token family for a user who has just authenticated. Caller holds the transaction. */
    TokenPair startSession(User user) {
        return issue(user, UuidV7.generate(clock));
    }

    /**
     * Rotates {@code presented}. Returns empty for unknown, expired, revoked or reused tokens; reuse
     * also revokes the family, and that revocation commits even though the caller gets a 401.
     */
    @Transactional
    public Optional<TokenPair> refresh(String presented) {
        if (!RefreshTokens.wellFormed(presented)) {
            return Optional.empty();
        }
        Optional<RefreshTokenState> found = refreshTokens.lockByHash(RefreshTokens.hash(presented));
        if (found.isEmpty()) {
            return Optional.empty();
        }
        RefreshTokenState token = found.get();
        if (token.getRotated()) {
            int revoked = refreshTokens.revokeFamily(token.getFamilyId());
            meters.counter("refresh_token_reuse_detected").increment();
            log.warn("Refresh token reuse detected; revoked {} token(s) of family {}", revoked, token.getFamilyId());
            return Optional.empty();
        }
        if (token.getRevoked() || token.getExpired()) {
            return Optional.empty();
        }
        Optional<User> user = users.findById(token.getUserId()).filter(User::isActive);
        if (user.isEmpty()) {
            refreshTokens.revokeFamily(token.getFamilyId());
            return Optional.empty();
        }
        UUID replacementId = UuidV7.generate(clock);
        TokenPair pair = issue(user.get(), token.getFamilyId(), replacementId);
        refreshTokens.markRotated(token.getId(), replacementId);
        return Optional.of(pair);
    }

    /** Logout: revokes the presented token's whole family. Unknown tokens are ignored (no oracle). */
    @Transactional
    public void logout(String presented) {
        if (!RefreshTokens.wellFormed(presented)) {
            return;
        }
        refreshTokens.lockByHash(RefreshTokens.hash(presented))
                .ifPresent(token -> refreshTokens.revokeFamily(token.getFamilyId()));
    }

    private TokenPair issue(User user, UUID familyId) {
        return issue(user, familyId, UuidV7.generate(clock));
    }

    private TokenPair issue(User user, UUID familyId, UUID refreshTokenId) {
        String refreshValue = RefreshTokens.newValue();
        refreshTokens.insert(refreshTokenId, user.id(), familyId, RefreshTokens.hash(refreshValue),
                properties.refreshTokenTtl().toSeconds());
        TokenIssuer.IssuedToken access = tokenIssuer.userAccessToken(user.id(),
                user.roles().stream().map(Role::name).sorted().toList());
        return new TokenPair(access.value(), access.expiresInSeconds(), refreshValue);
    }
}
