package com.dcp.messaging.inbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dcp.events.MessageContract;
import org.junit.jupiter.api.Test;

/** One message type sent by two publishers is selected by its route, never by its envelope (ADR-0007 §5). */
class InboxHandlersTest {

    record Fenced(String by) {
    }

    private static final MessageContract<Fenced> FROM_INVENTORY = new MessageContract<>("OrderFenced", 1,
            "commerce.replies", "order.inventory-fenced", Fenced.class);
    private static final MessageContract<Fenced> FROM_PAYMENT = new MessageContract<>("OrderFenced", 1,
            "commerce.replies", "order.payment-fenced", Fenced.class);

    @Test
    void theDeliveryRouteSelectsTheContract() {
        MessageHandler<Fenced> inventory = envelope -> { };
        MessageHandler<Fenced> payment = envelope -> { };
        InboxHandlers handlers = new InboxHandlers().on(FROM_INVENTORY, inventory).on(FROM_PAYMENT, payment);

        assertThat(handlers.knows("OrderFenced")).isTrue();
        assertThat(handlers.find("OrderFenced", "commerce.replies", "order.inventory-fenced")).get()
                .satisfies(r -> assertThat(r.handler()).isSameAs(inventory));
        assertThat(handlers.find("OrderFenced", "commerce.replies", "order.payment-fenced")).get()
                .satisfies(r -> assertThat(r.handler()).isSameAs(payment));
        assertThat(handlers.find("OrderFenced", "commerce.replies", "order.catalog-fenced")).isEmpty();
        assertThat(handlers.find("OrderFenced", "commerce.events", "order.payment-fenced")).isEmpty();
        assertThat(handlers.routes("OrderFenced"))
                .isEqualTo("commerce.replies/order.inventory-fenced, commerce.replies/order.payment-fenced");
        assertThat(handlers.knows("ProductCreated")).isFalse();
    }

    @Test
    void theSameTypeOnTheSameRouteCannotBeRegisteredTwice() {
        InboxHandlers handlers = new InboxHandlers().on(FROM_INVENTORY, envelope -> { });
        assertThatThrownBy(() -> handlers.on(FROM_INVENTORY, envelope -> { }))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("Duplicate handler for OrderFenced");
    }
}
