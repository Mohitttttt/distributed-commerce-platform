package com.dcp.notification.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Notification settings ({@code dcp.notification.*}).
 *
 * @param delivery        {@code log} (simulated, the default) or {@code smtp} (the {@code mail} profile)
 * @param operatorAddress where operator notifications go
 * @param maxAttempts     deliveries of one event before it is parked in the DLQ: the queue policy's
 *                        {@code delivery-limit} plus one (4 + 1, ADR-0003 gate G1). The notification
 *                        is marked {@code FAILED} on the last one
 * @param claimLease      how long one consumer owns a notification while delivering it, with no
 *                        transaction open; another delivery of the same event meanwhile is retried
 *                        by the broker. Must exceed the longest SMTP exchange
 *                        ({@link Smtp#maxExchange()})
 * @param smtp            SMTP catcher settings, used when {@code delivery = smtp}
 */
@ConfigurationProperties("dcp.notification")
public record NotificationProperties(String delivery, String operatorAddress, Integer maxAttempts,
                                     Duration claimLease, Smtp smtp) {

    public NotificationProperties {
        delivery = delivery == null ? "log" : delivery;
        if (!delivery.equals("log") && !delivery.equals("smtp")) {
            throw new IllegalArgumentException("dcp.notification.delivery must be log or smtp");
        }
        if (operatorAddress == null || operatorAddress.isBlank()) {
            throw new IllegalArgumentException("dcp.notification.operator-address is required");
        }
        maxAttempts = maxAttempts == null ? 5 : maxAttempts;
        if (maxAttempts < 1 || maxAttempts > 20) {
            throw new IllegalArgumentException("dcp.notification.max-attempts must be 1..20");
        }
        smtp = smtp == null ? new Smtp(null, null, null, null, null) : smtp;
        claimLease = claimLease == null ? Duration.ofMinutes(2) : claimLease;
        if (claimLease.compareTo(smtp.maxExchange().multipliedBy(2)) < 0) {
            throw new IllegalArgumentException("dcp.notification.claim-lease must be at least twice the longest SMTP "
                    + "exchange (" + smtp.maxExchange() + "), so a delivery in progress is never taken over");
        }
    }

    /** Connect plus the replies of one SMTP session, each bounded by {@code smtp.timeout}. */
    public static final int SMTP_EXCHANGE_TIMEOUTS = 8;

    public record Smtp(String host, Integer port, String from, String heloName, Duration timeout) {

        public Smtp {
            host = host == null ? "localhost" : host;
            port = port == null ? 1025 : port;
            from = from == null ? "no-reply@dcp.local" : from;
            heloName = heloName == null ? "notification-service.dcp.local" : heloName;
            timeout = timeout == null ? Duration.ofSeconds(5) : timeout;
            if (timeout.isZero() || timeout.isNegative()) {
                throw new IllegalArgumentException("dcp.notification.smtp.timeout must be positive");
            }
        }

        /** The longest one delivery may take: SmtpNotifier enforces this overall deadline. */
        public Duration maxExchange() {
            return timeout.multipliedBy(SMTP_EXCHANGE_TIMEOUTS);
        }
    }
}
