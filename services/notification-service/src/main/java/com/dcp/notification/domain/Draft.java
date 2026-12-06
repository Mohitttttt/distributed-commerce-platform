package com.dcp.notification.domain;

import java.util.Map;
import java.util.UUID;

/**
 * A notification derived from one event, before delivery: who it is for, and its rendered text.
 * {@code userId} is null for operator notifications.
 */
public record Draft(NotificationType type, UUID userId, String subject, String body, Map<String, Object> facts) {

    public Draft {
        if (type == null || subject == null || body == null || facts == null) {
            throw new IllegalArgumentException("type, subject, body and facts are required");
        }
        if ((type.audience() == NotificationType.Audience.CUSTOMER) != (userId != null)) {
            throw new IllegalArgumentException(type + " needs " + (userId == null ? "a" : "no") + " user");
        }
        facts = Map.copyOf(facts);
    }
}
