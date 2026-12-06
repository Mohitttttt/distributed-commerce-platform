package com.dcp.notification.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dcp.events.identity.IdentityEvents.UserRegistered;
import com.dcp.events.order.OrderEvents.OrderOutcome;
import com.dcp.events.order.OrderEvents.ReconciliationRequired;
import com.dcp.notification.domain.NotificationType.Audience;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class TemplatesTest {

    static final UUID ORDER = UUID.fromString("0190a000-0000-7000-8000-000000000001");
    static final UUID CUSTOMER = UUID.fromString("0190a000-0000-7000-8000-000000000002");

    static OrderOutcome outcome(String status, String reason) {
        return new OrderOutcome(ORDER, CUSTOMER, status, new BigDecimal("42.5"), "USD", reason, 1);
    }

    @Test
    void eachOrderOutcomeHasItsOwnText() {
        assertThat(Templates.order(NotificationType.ORDER_CONFIRMED, outcome("CONFIRMED", null)).body())
                .isEqualTo("Order " + ORDER + " is confirmed. 42.50 USD has been charged.");
        assertThat(Templates.order(NotificationType.ORDER_REJECTED, outcome("REJECTED", "OUT_OF_STOCK")).body())
                .isEqualTo("Order " + ORDER + " could not be placed and nothing was charged. Reason: out of stock.");
        assertThat(Templates.order(NotificationType.ORDER_CANCELLED, outcome("CANCELLED", "CUSTOMER_CANCEL")).subject())
                .isEqualTo("Order " + ORDER + " cancelled");
        assertThat(Templates.order(NotificationType.ORDER_REFUNDED, outcome("REFUNDED", null)).body())
                .isEqualTo("Order " + ORDER + " has been refunded: 42.50 USD.");
    }

    @Test
    void orderNotificationsBelongToTheCustomerAndCarryOnlyEventFacts() {
        Draft draft = Templates.order(NotificationType.ORDER_CONFIRMED, outcome("CONFIRMED", null));
        assertThat(draft.userId()).isEqualTo(CUSTOMER);
        assertThat(draft.facts()).containsOnlyKeys("orderId", "status", "totalAmount", "currency");
    }

    @ParameterizedTest
    @EnumSource(value = NotificationType.class, names = {"USER_REGISTERED", "RECONCILIATION_REQUIRED"})
    void onlyOrderOutcomesUseTheOrderTemplate(NotificationType type) {
        assertThatThrownBy(() -> Templates.order(type, outcome("CONFIRMED", null)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void reconciliationCasesGoToOperatorsWithoutAUser() {
        UUID caseId = UUID.randomUUID();
        Draft draft = Templates.reconciliationRequired(new ReconciliationRequired(ORDER, caseId, null,
                "OUTCOME_UNRESOLVED", "OPEN", "INVENTORY_COMMITTED"));
        assertThat(draft.type().audience()).isEqualTo(Audience.OPERATOR);
        assertThat(draft.userId()).isNull();
        assertThat(draft.subject()).isEqualTo("[ops] Reconciliation case " + caseId + ": OUTCOME_UNRESOLVED");
        assertThat(draft.facts()).doesNotContainKey("sagaId");
    }

    @Test
    void registrationsAreWelcomedWithoutRepeatingTheAddress() {
        Draft draft = Templates.userRegistered(new UserRegistered(CUSTOMER, "jane@dcp.test", Instant.EPOCH));
        assertThat(draft.userId()).isEqualTo(CUSTOMER);
        assertThat(draft.body()).doesNotContain("jane");
        assertThat(draft.facts()).doesNotContainKey("email");
    }

    @Test
    void draftsCheckTheirAudience() {
        assertThatThrownBy(() -> new Draft(NotificationType.ORDER_CONFIRMED, null, "s", "b", java.util.Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Draft(NotificationType.RECONCILIATION_REQUIRED, CUSTOMER, "s", "b",
                java.util.Map.of())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void amountsAreRenderedWithTwoDecimals() {
        assertThat(Templates.money(new BigDecimal("7"), "EUR")).isEqualTo("7.00 EUR");
        assertThat(Templates.money(null, "EUR")).isEqualTo("the order total");
    }
}
