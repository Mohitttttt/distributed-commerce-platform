package com.dcp.events.order;

import com.dcp.events.Exchanges;
import com.dcp.events.MessageContract;
import java.math.BigDecimal;
import java.util.UUID;

/**
 * Order outcome events on {@code commerce.events} (PROJECT_SPEC.md §4.5, §4.7), consumed by
 * Notification. Keys match order-service's topic permission.
 */
public final class OrderEvents {

    public static final String AGGREGATE_TYPE = "Order";

    public static final MessageContract<OrderOutcome> ORDER_CONFIRMED = event("OrderConfirmed", "order.confirmed");
    public static final MessageContract<OrderOutcome> ORDER_REJECTED = event("OrderRejected", "order.rejected");
    public static final MessageContract<OrderOutcome> ORDER_CANCELLED = event("OrderCancelled", "order.cancelled");
    public static final MessageContract<OrderOutcome> ORDER_REFUNDED = event("OrderRefunded", "order.refunded");
    public static final MessageContract<ReconciliationRequired> ORDER_RECONCILIATION_REQUIRED = new MessageContract<>(
            "OrderReconciliationRequired", 1, Exchanges.EVENTS, "order.reconciliation-required",
            ReconciliationRequired.class);

    private OrderEvents() {
    }

    private static MessageContract<OrderOutcome> event(String type, String key) {
        return new MessageContract<>(type, 1, Exchanges.EVENTS, key, OrderOutcome.class);
    }

    /**
     * A final order outcome. {@code reason} is the rejection reason or cancellation trigger, null
     * for confirmation.
     */
    public record OrderOutcome(UUID orderId, UUID customerId, String status, BigDecimal totalAmount, String currency,
                               String reason, long sagaGeneration) {
    }

    /** Operator notification: automatic progress stopped and a reconciliation case was opened. */
    public record ReconciliationRequired(UUID orderId, UUID caseId, UUID sagaId, String reason, String caseStatus,
                                         String orderStatus) {
    }
}
