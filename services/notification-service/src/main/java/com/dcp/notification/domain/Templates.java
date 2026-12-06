package com.dcp.notification.domain;

import com.dcp.events.identity.IdentityEvents.UserRegistered;
import com.dcp.events.order.OrderEvents.OrderOutcome;
import com.dcp.events.order.OrderEvents.ReconciliationRequired;
import com.dcp.notification.domain.NotificationType.Audience;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Renders events into notifications. Pure: no I/O, no clock. Texts carry only what the event says
 * (no prices recomputed, no addresses), so a notification never disagrees with its source event.
 */
public final class Templates {

    private Templates() {
    }

    public static Draft userRegistered(UserRegistered e) {
        return new Draft(NotificationType.USER_REGISTERED, Objects.requireNonNull(e.userId(), "userId"),
                "Welcome to DCP", "Your account has been created. You can now sign in and place orders.",
                Map.of("userId", e.userId().toString()));
    }

    public static Draft order(NotificationType type, OrderOutcome e) {
        if (type.audience() != Audience.CUSTOMER || type == NotificationType.USER_REGISTERED) {
            throw new IllegalArgumentException(type + " is not an order outcome");
        }
        String order = "Order " + Objects.requireNonNull(e.orderId(), "orderId");
        String total = money(e.totalAmount(), e.currency());
        String reason = e.reason() == null || e.reason().isBlank() ? "" : " Reason: " + readable(e.reason()) + ".";
        String subject;
        String body;
        switch (type) {
            case ORDER_CONFIRMED -> {
                subject = order + " confirmed";
                body = order + " is confirmed. " + total + " has been charged.";
            }
            case ORDER_REJECTED -> {
                subject = order + " could not be placed";
                body = order + " could not be placed and nothing was charged." + reason;
            }
            case ORDER_CANCELLED -> {
                subject = order + " cancelled";
                body = order + " is cancelled. Any amount held or charged (" + total + ") has been released or "
                        + "refunded." + reason;
            }
            default -> {
                subject = order + " refunded";
                body = order + " has been refunded: " + total + ".";
            }
        }
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("orderId", e.orderId().toString());
        facts.put("status", e.status());
        facts.put("totalAmount", e.totalAmount() == null ? null : e.totalAmount().toPlainString());
        facts.put("currency", e.currency());
        facts.put("reason", e.reason());
        facts.values().removeIf(Objects::isNull);
        return new Draft(type, Objects.requireNonNull(e.customerId(), "customerId"), subject, body, facts);
    }

    public static Draft reconciliationRequired(ReconciliationRequired e) {
        String subject = "[ops] Reconciliation case " + Objects.requireNonNull(e.caseId(), "caseId") + ": "
                + e.reason();
        String body = "Order " + e.orderId() + " (" + e.orderStatus() + ") needs attention: case " + e.caseId()
                + " is " + e.caseStatus() + " with reason " + e.reason() + "."
                + (e.sagaId() == null ? "" : " Saga " + e.sagaId() + ".")
                + " See GET /api/v1/admin/reconciliation-cases and the reconciliation runbook.";
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("orderId", String.valueOf(e.orderId()));
        facts.put("caseId", e.caseId().toString());
        facts.put("reason", e.reason());
        facts.put("caseStatus", e.caseStatus());
        facts.put("orderStatus", e.orderStatus());
        if (e.sagaId() != null) {
            facts.put("sagaId", e.sagaId().toString());
        }
        facts.values().removeIf(Objects::isNull);
        return new Draft(NotificationType.RECONCILIATION_REQUIRED, null, subject, body, facts);
    }

    static String money(BigDecimal amount, String currency) {
        if (amount == null) {
            return "the order total";
        }
        return amount.setScale(2, RoundingMode.HALF_UP).toPlainString() + (currency == null ? "" : " " + currency);
    }

    /** {@code PAYMENT_DECLINED} → {@code payment declined}. */
    static String readable(String code) {
        return code.toLowerCase(java.util.Locale.ROOT).replace('_', ' ');
    }
}
