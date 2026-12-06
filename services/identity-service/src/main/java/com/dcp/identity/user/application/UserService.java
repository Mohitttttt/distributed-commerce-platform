package com.dcp.identity.user.application;

import com.dcp.events.identity.IdentityEvents;
import com.dcp.events.identity.IdentityEvents.UserRegistered;
import com.dcp.identity.config.IdentityProperties;
import com.dcp.identity.user.domain.EmailAddress;
import com.dcp.identity.user.domain.PasswordPolicy;
import com.dcp.identity.user.domain.Role;
import com.dcp.identity.user.domain.User;
import com.dcp.identity.user.persistence.UserRepository;
import com.dcp.web.error.ApiException;
import com.dcp.messaging.outbox.OutboxWriter;
import com.dcp.web.id.UuidV7;
import java.time.Clock;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/** Registration, profile lookup and role administration (PROJECT_SPEC.md §4.2). */
@Service
public class UserService {

    private static final Logger log = LoggerFactory.getLogger(UserService.class);

    private final UserRepository users;
    private final PasswordEncoder passwordEncoder;
    private final PasswordPolicy passwordPolicy;
    private final IdentityProperties properties;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final OutboxWriter outbox;

    public UserService(UserRepository users, PasswordEncoder passwordEncoder, PasswordPolicy passwordPolicy,
                       IdentityProperties properties, TransactionTemplate transactions, Clock clock,
                       OutboxWriter outbox) {
        this.outbox = outbox;
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.passwordPolicy = passwordPolicy;
        this.properties = properties;
        this.transactions = transactions;
        this.clock = clock;
    }

    /** Policy violations for {@code password}; checked before anything touches the database. */
    public List<String> passwordViolations(String email, String password) {
        return passwordPolicy.violations(password, EmailAddress.normalise(email));
    }

    /**
     * Creates a {@code CUSTOMER}. The outcome is deliberately not reported: an existing email and a
     * new one look the same to the caller, and both pay the cost of one hash.
     */
    public void register(String email, String password) {
        String normalised = EmailAddress.normalise(email);
        String hash = passwordEncoder.encode(password);
        try {
            transactions.executeWithoutResult(status -> {
                if (!users.existsByEmail(normalised)) {
                    UUID id = UuidV7.generate(clock);
                    users.saveAndFlush(new User(id, normalised, hash, EnumSet.of(Role.CUSTOMER)));
                    // Same transaction as the account: the event exists if and only if the user does.
                    outbox.append(IdentityEvents.USER_REGISTERED, IdentityEvents.AGGREGATE_TYPE, id.toString(),
                            new UserRegistered(id, normalised, clock.instant()), id, null);
                }
            });
        } catch (DataIntegrityViolationException concurrentDuplicate) {
            // Another request registered the same email first; same generic outcome.
        }
    }

    @Transactional(readOnly = true)
    public User get(UUID userId) {
        return users.findById(userId).orElseThrow(UserService::notFound);
    }

    /** Replaces a user's roles. An admin cannot remove their own ADMIN role (no self-lockout). */
    @Transactional
    public User replaceRoles(UUID actingAdminId, UUID userId, Set<Role> roles) {
        User user = users.findById(userId).orElseThrow(UserService::notFound);
        if (actingAdminId.equals(userId) && !roles.contains(Role.ADMIN)) {
            throw new ApiException(HttpStatus.CONFLICT, "self-demotion", "Conflict",
                    "Administrators cannot remove their own ADMIN role.");
        }
        user.replaceRoles(roles);
        return users.saveAndFlush(user);
    }

    /** Creates the configured bootstrap administrator if absent (local/dev setups). */
    @EventListener(ApplicationReadyEvent.class)
    public void createBootstrapAdmin() {
        IdentityProperties.BootstrapAdmin admin = properties.bootstrapAdmin();
        if (admin == null || !admin.configured()) {
            return;
        }
        String email = EmailAddress.normalise(admin.email());
        List<String> violations = passwordPolicy.violations(admin.password(), email);
        if (!violations.isEmpty()) {
            throw new IllegalStateException("Bootstrap admin password violates the password policy: " + violations);
        }
        transactions.executeWithoutResult(status -> {
            if (!users.existsByEmail(email)) {
                users.save(new User(UuidV7.generate(clock), email, passwordEncoder.encode(admin.password()),
                        EnumSet.of(Role.CUSTOMER, Role.ADMIN)));
                log.info("Created bootstrap administrator account");
            }
        });
    }

    private static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "user-not-found", "Not found", "No such user.");
    }
}
