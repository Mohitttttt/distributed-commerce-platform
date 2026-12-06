package com.dcp.notification.domain;

/** What a notification reports (PROJECT_SPEC.md §4.7). */
public enum NotificationType {
    USER_REGISTERED(Audience.CUSTOMER),
    ORDER_CONFIRMED(Audience.CUSTOMER),
    ORDER_REJECTED(Audience.CUSTOMER),
    ORDER_CANCELLED(Audience.CUSTOMER),
    ORDER_REFUNDED(Audience.CUSTOMER),
    /** Operator notification: automatic progress stopped and a reconciliation case was opened. */
    RECONCILIATION_REQUIRED(Audience.OPERATOR);

    private final Audience audience;

    NotificationType(Audience audience) {
        this.audience = audience;
    }

    public Audience audience() {
        return audience;
    }

    public enum Audience {
        CUSTOMER, OPERATOR
    }

    /** {@code EMAIL} needs a known address; without one the notification is kept for the API only. */
    public enum Channel {
        EMAIL, IN_APP
    }

    public enum Status {
        PENDING, SENT, FAILED
    }
}
