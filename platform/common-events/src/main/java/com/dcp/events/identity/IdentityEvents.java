package com.dcp.events.identity;

import com.dcp.events.Exchanges;
import com.dcp.events.MessageContract;
import java.time.Instant;
import java.util.UUID;

/**
 * Identity events on {@code commerce.events} (PROJECT_SPEC.md §4.2, §4.7). The routing key matches
 * identity-service's topic permission ({@code ^identity\.user-registered$}).
 */
public final class IdentityEvents {

    public static final String AGGREGATE_TYPE = "User";

    public static final MessageContract<UserRegistered> USER_REGISTERED = new MessageContract<>("UserRegistered", 1,
            Exchanges.EVENTS, "identity.user-registered", UserRegistered.class);

    private IdentityEvents() {
    }

    /**
     * A customer account was created. {@code email} is the normalised address; Notification keeps it
     * as its own recipient record, since order events carry only {@code customerId} (ADR-0009).
     */
    public record UserRegistered(UUID userId, String email, Instant registeredAt) {
    }
}
