package com.dcp.notification.delivery;

/**
 * A failed delivery. Transient failures (connection problems, SMTP 4xx) are retried by redelivering
 * the event; permanent ones (SMTP 5xx, an unusable address) are not (ADR-0009).
 */
public class DeliveryException extends RuntimeException {

    private final boolean permanent;

    private DeliveryException(String message, boolean permanent, Throwable cause) {
        super(message, cause);
        this.permanent = permanent;
    }

    public static DeliveryException transientFailure(String message, Throwable cause) {
        return new DeliveryException(message, false, cause);
    }

    public static DeliveryException permanentFailure(String message) {
        return new DeliveryException(message, true, null);
    }

    public boolean permanent() {
        return permanent;
    }
}
