package com.dcp.notification.delivery;

import java.util.UUID;

/** One message to deliver. {@code to} is null for an in-app notification. */
public record Message(UUID notificationId, String to, String subject, String body) {
}
