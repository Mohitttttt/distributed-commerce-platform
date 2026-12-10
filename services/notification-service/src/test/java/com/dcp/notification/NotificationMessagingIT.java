package com.dcp.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.dcp.events.MessageEnvelope;
import com.dcp.events.identity.IdentityEvents.UserRegistered;
import com.dcp.events.order.OrderEvents.OrderOutcome;
import com.dcp.events.order.OrderEvents.ReconciliationRequired;
import com.dcp.messaging.broker.RabbitMqBroker;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.GetResponse;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Notification on the provisioned broker (PROJECT_SPEC.md §4.7, Phase 6 exit criterion): duplicate
 * events have one effect; transient failures are retried by the broker with backoff; exhausted and
 * permanent failures are marked {@code FAILED} and parked in {@code notification.events.q.dlq}.
 */
class NotificationMessagingIT extends AbstractNotificationIT {

    /** Everything seen on the DLQ in this JVM, by message id (tests share the queue). */
    private static final Set<String> PARKED = ConcurrentHashMap.newKeySet();

    @Autowired
    MeterRegistry meters;

    UUID register(String email) throws Exception {
        UUID userId = UUID.randomUUID();
        MessageEnvelope<UserRegistered> event = envelope("UserRegistered", "identity-service", "User",
                userId.toString(), new UserRegistered(userId, email, Instant.now()));
        publish("identity-service", "identity.user-registered", event);
        await().atMost(Duration.ofSeconds(20)).until(() -> jdbc.queryForObject(
                "SELECT count(*) FROM recipient WHERE user_id = ?", Integer.class, userId) == 1);
        return userId;
    }

    static MessageEnvelope<OrderOutcome> outcome(String type, UUID customerId, String status, String reason) {
        UUID orderId = UUID.randomUUID();
        return envelope(type, "order-service", "Order", orderId.toString(), new OrderOutcome(orderId, customerId,
                status, new BigDecimal("42.50"), "USD", reason, 1));
    }

    String status(UUID sourceEventId) {
        return jdbc.queryForList("SELECT status || ':' || attempts FROM notification WHERE source_event_id = ?",
                String.class, sourceEventId).stream().findFirst().orElse("-");
    }

    double duplicates(String type) {
        Counter counter = meters.find("messages_consumed").tags("consumer", "notification-service", "type", type,
                "outcome", "duplicate").counter();
        return counter == null ? 0 : counter.count();
    }

    static boolean parked(UUID messageId) throws Exception {
        try (Connection connection = RabbitMqBroker.shared().connectAsAdministrator();
             Channel channel = connection.createChannel()) {
            GetResponse response;
            while ((response = channel.basicGet("notification.events.q.dlq", true)) != null) {
                PARKED.add(JSON.readTree(response.getBody()).get("messageId").asString());
            }
        }
        return PARKED.contains(messageId.toString());
    }

    @Test
    void aDuplicateEventCreatesOneNotificationAndSendsOneEmail() throws Exception {
        String email = uniqueEmail();
        UUID customer = register(email);
        MessageEnvelope<OrderOutcome> confirmed = outcome("OrderConfirmed", customer, "CONFIRMED", null);
        double before = duplicates("OrderConfirmed");

        // Redelivery as it happens in practice: the same message published twice at once, then again
        // after it was processed.
        publish("order-service", "order.confirmed", confirmed);
        publish("order-service", "order.confirmed", confirmed);
        await().atMost(Duration.ofSeconds(20)).until(() -> status(confirmed.messageId()).equals("SENT:1"));
        publish("order-service", "order.confirmed", confirmed);
        await().atMost(Duration.ofSeconds(20)).until(() -> duplicates("OrderConfirmed") >= before + 2);

        assertThat(notificationsFor(confirmed.messageId())).isOne();
        assertThat(status(confirmed.messageId())).isEqualTo("SENT:1");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM processed_message WHERE message_id = ?", Integer.class,
                confirmed.messageId())).isOne();
        assertThat(SMTP.to(email)).filteredOn(m -> m.data().contains("confirmed")).hasSize(1);
        Map<String, Object> row = notificationFor(confirmed.messageId());
        assertThat(row).containsEntry("type", "ORDER_CONFIRMED").containsEntry("channel", "EMAIL")
                .containsEntry("recipient", email).containsEntry("audience", "CUSTOMER");
        assertThat(SMTP.to(email).stream().filter(m -> m.data().contains("confirmed")).findFirst().orElseThrow().data())
                .contains("Subject: Order " + confirmed.payload().orderId() + " confirmed")
                .contains("42.50 USD has been charged");
    }

    @Test
    void noDatabaseTransactionIsOpenWhileAMessageIsBeingSent() throws Exception {
        String email = uniqueEmail();
        UUID customer = register(email);
        FakeSmtpServer.Stall stall = SMTP.stall(email);
        MessageEnvelope<OrderOutcome> rejected = outcome("OrderRejected", customer, "REJECTED", "OUT_OF_STOCK");

        publish("order-service", "order.rejected", rejected);

        assertThat(stall.awaitReached(Duration.ofSeconds(20))).as("SMTP reached RCPT").isTrue();
        try {
            // The mail server is mid-conversation (ADR-0009): the attempt is committed and claimed,
            // and no transaction, inbox row or lock is held open across the remote call.
            assertThat(jdbc.queryForObject("""
                    SELECT count(*) FROM pg_stat_activity
                    WHERE datname = current_database() AND state LIKE 'idle in transaction%'
                    """, Integer.class)).isZero();
            assertThat(status(rejected.messageId())).isEqualTo("PENDING:1");
            assertThat(jdbc.queryForObject("SELECT claimed_until > now() FROM notification WHERE source_event_id = ?",
                    Boolean.class, rejected.messageId())).isTrue();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM processed_message WHERE message_id = ?",
                    Integer.class, rejected.messageId())).isZero();
        } finally {
            stall.release();
        }

        await().atMost(Duration.ofSeconds(20)).until(() -> jdbc.queryForObject(
                "SELECT count(*) FROM processed_message WHERE message_id = ?", Integer.class,
                rejected.messageId()) == 1);
        assertThat(status(rejected.messageId())).isEqualTo("SENT:1");
        assertThat(jdbc.queryForObject("SELECT claimed_until IS NULL FROM notification WHERE source_event_id = ?",
                Boolean.class, rejected.messageId())).isTrue();
        assertThat(SMTP.to(email)).filteredOn(m -> m.data().contains("could not be placed")).hasSize(1);
    }

    @Test
    void aTransientFailureIsRetriedByTheBrokerAndStillSendsOnce() throws Exception {
        String email = uniqueEmail();
        UUID customer = register(email);
        SMTP.failNext(email, 2, "451 4.3.0 try again later");
        MessageEnvelope<OrderOutcome> cancelled = outcome("OrderCancelled", customer, "CANCELLED", "CUSTOMER_CANCEL");

        publish("order-service", "order.cancelled", cancelled);

        await().atMost(Duration.ofSeconds(40)).until(() -> status(cancelled.messageId()).equals("SENT:3"));
        assertThat(SMTP.to(email)).filteredOn(m -> m.data().contains("cancelled")).hasSize(1);
        assertThat(notificationFor(cancelled.messageId())).containsEntry("last_error", null);
        assertThat(parked(cancelled.messageId())).isFalse();
    }

    @Test
    void aPermanentFailureIsMarkedFailedAndParkedAtOnce() throws Exception {
        String email = uniqueEmail();
        UUID customer = register(email);
        SMTP.failAlways(email, "550 5.1.1 no such mailbox");
        MessageEnvelope<OrderOutcome> rejected = outcome("OrderRejected", customer, "REJECTED", "OUT_OF_STOCK");

        publish("order-service", "order.rejected", rejected);

        await().atMost(Duration.ofSeconds(20)).until(() -> parked(rejected.messageId()));
        assertThat(status(rejected.messageId())).isEqualTo("FAILED:1");
        assertThat((String) notificationFor(rejected.messageId()).get("last_error")).contains("550");
        assertThat(SMTP.to(email)).filteredOn(m -> m.data().contains("could not be placed")).isEmpty();
    }

    @Test
    void retriesStopAfterTheQueuesDeliveryLimitAndTheEventIsParked() throws Exception {
        String email = uniqueEmail();
        UUID customer = register(email);
        SMTP.failAlways(email, "451 4.4.1 mailbox busy");
        MessageEnvelope<OrderOutcome> refunded = outcome("OrderRefunded", customer, "REFUNDED", null);

        publish("order-service", "order.refunded", refunded);

        // delivery-limit 4: five deliveries with broker delays of 2, 4, 6 and 8 s (ADR-0003 G1).
        await().atMost(Duration.ofSeconds(90)).pollInterval(Duration.ofSeconds(1)).until(() -> parked(
                refunded.messageId()));
        assertThat(status(refunded.messageId())).isEqualTo("FAILED:5");
        assertThat(notificationsFor(refunded.messageId())).isOne();
    }

    @Test
    void reconciliationCasesNotifyTheOperator() throws Exception {
        UUID orderId = UUID.randomUUID();
        UUID caseId = UUID.randomUUID();
        MessageEnvelope<ReconciliationRequired> required = envelope("OrderReconciliationRequired", "order-service",
                "Order", orderId.toString(), new ReconciliationRequired(orderId, caseId, UUID.randomUUID(),
                        "OUTCOME_UNRESOLVED", "OPEN", "INVENTORY_COMMITTED"));

        publish("order-service", "order.reconciliation-required", required);

        await().atMost(Duration.ofSeconds(20)).until(() -> status(required.messageId()).equals("SENT:1"));
        assertThat(notificationFor(required.messageId())).containsEntry("audience", "OPERATOR")
                .containsEntry("user_id", null).containsEntry("recipient", OPERATOR);
        assertThat(SMTP.to(OPERATOR)).anySatisfy(m -> assertThat(m.data()).contains(caseId.toString())
                .contains("OUTCOME_UNRESOLVED"));
    }

    @Test
    void aRegistrationIsWelcomedAndACustomerWithoutAnAddressIsNotifiedInApp() throws Exception {
        String email = uniqueEmail();
        UUID customer = register(email);
        String welcome = jdbc.queryForObject("SELECT source_event_id::text FROM notification WHERE user_id = ? "
                + "AND type = 'USER_REGISTERED'", String.class, customer);
        await().atMost(Duration.ofSeconds(20)).until(() -> status(UUID.fromString(welcome)).equals("SENT:1"));
        assertThat(SMTP.to(email)).anySatisfy(m -> assertThat(m.data()).contains("Subject: Welcome to DCP"));

        MessageEnvelope<OrderOutcome> unknown = outcome("OrderConfirmed", UUID.randomUUID(), "CONFIRMED", null);
        publish("order-service", "order.confirmed", unknown);
        await().atMost(Duration.ofSeconds(20)).until(() -> status(unknown.messageId()).equals("SENT:1"));
        assertThat(notificationFor(unknown.messageId())).containsEntry("channel", "IN_APP")
                .containsEntry("recipient", null);
    }

    @Test
    void onlyThePermittedPublisherCanProduceEachEvent() {
        MessageEnvelope<OrderOutcome> forged = outcome("OrderConfirmed", UUID.randomUUID(), "CONFIRMED", null);
        for (String user : new String[] {"catalog-service", "inventory-service", "payment-service",
                "identity-service", "notification-service"}) {
            assertThatThrownBy(() -> publish(user, "order.confirmed", forged)).as(user)
                    .hasStackTraceContaining("ACCESS_REFUSED");
        }
        UUID userId = UUID.randomUUID();
        assertThatThrownBy(() -> publish("order-service", "identity.user-registered", envelope("UserRegistered",
                "order-service", "User", userId.toString(), new UserRegistered(userId, "x@dcp.test", Instant.now()))))
                .hasStackTraceContaining("ACCESS_REFUSED");
    }
}
