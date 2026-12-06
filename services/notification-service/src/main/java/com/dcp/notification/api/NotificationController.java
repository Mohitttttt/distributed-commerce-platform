package com.dcp.notification.api;

import com.dcp.notification.notification.NotificationRepository;
import com.dcp.notification.notification.NotificationRepository.View;
import java.util.List;
import java.util.UUID;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** {@code GET /api/v1/notifications}: the caller's own notifications, newest first (§4.7). */
@RestController
@RequestMapping("/api/v1/notifications")
public class NotificationController {

    private final NotificationRepository notifications;

    public NotificationController(NotificationRepository notifications) {
        this.notifications = notifications;
    }

    @GetMapping
    public List<View> mine(@RequestParam(defaultValue = "50") int limit, Authentication authentication) {
        UUID caller = UUID.fromString(authentication.getName());
        return notifications.ofUser(caller, Math.max(1, Math.min(limit, 200)));
    }
}
