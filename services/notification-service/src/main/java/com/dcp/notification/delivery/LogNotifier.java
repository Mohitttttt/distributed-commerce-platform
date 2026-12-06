package com.dcp.notification.delivery;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Simulated delivery (the default, PROJECT_SPEC.md §1.2, §4.7): one structured log line per message.
 * The body is not logged; it is stored with the notification and readable through the API.
 */
public class LogNotifier implements Notifier {

    private static final Logger log = LoggerFactory.getLogger("notification.delivery");

    @Override
    public void deliver(Message message) {
        log.info("notification delivered channel=log notificationId={} to={} subject=\"{}\"",
                message.notificationId(), message.to() == null ? "-" : mask(message.to()), message.subject());
    }

    /** {@code jane.doe@example.com} → {@code j***@example.com}: addresses are personal data. */
    static String mask(String address) {
        int at = address.indexOf('@');
        return at <= 0 ? "***" : address.charAt(0) + "***" + address.substring(at);
    }
}
