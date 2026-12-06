package com.dcp.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.dcp.events.MessageEnvelope;
import com.dcp.events.order.OrderEvents.OrderOutcome;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** {@code GET /api/v1/notifications} (§4.7): a user reads only their own notifications. */
class NotificationApiIT extends AbstractNotificationIT {

    @Test
    void usersSeeOnlyTheirOwnNotifications() throws Exception {
        UUID alice = UUID.randomUUID();
        UUID bob = UUID.randomUUID();
        for (UUID customer : new UUID[] {alice, bob}) {
            UUID orderId = UUID.randomUUID();
            MessageEnvelope<OrderOutcome> event = envelope("OrderConfirmed", "order-service", "Order",
                    orderId.toString(), new OrderOutcome(orderId, customer, "CONFIRMED", new BigDecimal("10.00"),
                            "USD", null, 1));
            publish("order-service", "order.confirmed", event);
            await().atMost(Duration.ofSeconds(20)).until(() -> notificationsFor(event.messageId()) == 1);
        }

        Api.Response mine = api().get("/api/v1/notifications", TOKENS.customer(alice.toString())).assertStatus(200);

        assertThat(mine.json().size()).isOne();
        assertThat(mine.json().get(0).path("type").asString()).isEqualTo("ORDER_CONFIRMED");
        assertThat(mine.json().get(0).path("channel").asString()).isEqualTo("IN_APP");
        assertThat(mine.body()).doesNotContain(bob.toString());
    }

    @Test
    void theApiNeedsAUserToken() {
        api().get("/api/v1/notifications", null).assertStatus(401);
        api().get("/api/v1/notifications", TOKENS.service("order-service", "notification-service", "x"))
                .assertStatus(403);
        api().get("/api/v1/notifications/x", TOKENS.customer(UUID.randomUUID().toString())).assertStatus(403);
    }
}
