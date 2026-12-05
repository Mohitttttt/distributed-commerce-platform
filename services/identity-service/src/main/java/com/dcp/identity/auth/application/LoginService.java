package com.dcp.identity.auth.application;

import com.dcp.identity.auth.persistence.LoginAttempt;
import com.dcp.identity.auth.persistence.LoginAttemptRepository;
import com.dcp.identity.auth.persistence.LoginOutcome;
import com.dcp.identity.config.IdentityProperties;
import com.dcp.identity.user.domain.EmailAddress;
import com.dcp.identity.user.domain.User;
import com.dcp.identity.user.persistence.UserRepository;
import com.dcp.web.id.UuidV7;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.util.Optional;
import java.util.UUID;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Password login with the PostgreSQL account lockout of PROJECT_SPEC.md §9.3. The user row is
 * locked for the whole attempt, so concurrent attempts on one account are serialised and the
 * failure counter is exact. Every outcome is audited, and failures return normally (not by
 * exception) so the counter update and the audit row commit.
 */
@Service
public class LoginService {

    private final UserRepository users;
    private final LoginAttemptRepository attempts;
    private final SessionService sessions;
    private final PasswordEncoder passwordEncoder;
    private final IdentityProperties.Lockout lockout;
    private final Clock clock;
    private final MeterRegistry meters;
    /** Compared against when the account does not exist, so response time does not reveal that. */
    private final String dummyHash;

    public LoginService(UserRepository users, LoginAttemptRepository attempts, SessionService sessions,
                        PasswordEncoder passwordEncoder, IdentityProperties properties, Clock clock,
                        MeterRegistry meters) {
        this.users = users;
        this.attempts = attempts;
        this.sessions = sessions;
        this.passwordEncoder = passwordEncoder;
        this.lockout = properties.lockout();
        this.clock = clock;
        this.meters = meters;
        this.dummyHash = passwordEncoder.encode(RefreshTokens.newValue());
    }

    @Transactional
    public LoginResult login(String email, String password, String clientIp) {
        String normalised = EmailAddress.normalise(email);
        Optional<UUID> lockedId = users.lockByEmail(normalised);
        if (lockedId.isEmpty()) {
            passwordEncoder.matches(password, dummyHash);
            audit(null, clientIp, LoginOutcome.UNKNOWN_USER);
            return LoginResult.failed(LoginOutcome.UNKNOWN_USER);
        }
        UUID userId = lockedId.get();
        if (users.isLockedNow(userId)) {
            passwordEncoder.matches(password, dummyHash);
            audit(userId, clientIp, LoginOutcome.LOCKED);
            return LoginResult.failed(LoginOutcome.LOCKED);
        }
        User user = users.findById(userId).orElseThrow();
        if (!passwordEncoder.matches(password, user.passwordHash())) {
            boolean nowLocked = users.recordFailedLogin(userId, lockout.threshold(),
                    lockout.base().toSeconds(), lockout.max().toSeconds());
            if (nowLocked) {
                meters.counter("login_lockouts").increment();
            }
            audit(userId, clientIp, LoginOutcome.BAD_CREDENTIALS);
            return LoginResult.failed(LoginOutcome.BAD_CREDENTIALS);
        }
        if (!user.isActive()) {
            audit(userId, clientIp, LoginOutcome.DISABLED);
            return LoginResult.failed(LoginOutcome.DISABLED);
        }
        users.resetFailedLogins(userId);
        audit(userId, clientIp, LoginOutcome.SUCCESS);
        return LoginResult.succeeded(sessions.startSession(user));
    }

    /** Records a throttled attempt; separate so it commits even though no login is performed. */
    @Transactional
    public void auditThrottled(String clientIp) {
        audit(null, clientIp, LoginOutcome.THROTTLED);
    }

    private void audit(UUID userId, String clientIp, LoginOutcome outcome) {
        attempts.save(new LoginAttempt(UuidV7.generate(clock), userId, clientIp, outcome));
    }

    public record LoginResult(LoginOutcome outcome, TokenPair tokens) {

        static LoginResult failed(LoginOutcome outcome) {
            return new LoginResult(outcome, null);
        }

        static LoginResult succeeded(TokenPair tokens) {
            return new LoginResult(LoginOutcome.SUCCESS, tokens);
        }

        public boolean succeeded() {
            return outcome == LoginOutcome.SUCCESS;
        }
    }
}
