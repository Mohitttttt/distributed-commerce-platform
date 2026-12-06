package com.dcp.order.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Saga status (§6.2.4), step status (§6.2.5), handoff triggers and succession guards (§5.2.2, §6.2.2). */
class SagaRulesTest {

    private static final Set<String> SAGA_LEGAL = Set.of("RUNNING>COMPLETED", "RUNNING>HANDED_OFF",
            "RUNNING>SUSPENDED", "SUSPENDED>RUNNING", "SUSPENDED>COMPLETED", "SUSPENDED>HANDED_OFF",
            "SUSPENDED>QUARANTINED");

    @Test
    void sagaStatusTransitionsAreExactlyThoseOfSection624() {
        for (SagaStatus from : SagaStatus.values()) {
            for (SagaStatus to : SagaStatus.values()) {
                if (SAGA_LEGAL.contains(from + ">" + to)) {
                    assertThat(from.transitionTo(to, SagaType.PLACEMENT)).isEqualTo(to);
                } else {
                    assertThatThrownBy(() -> from.transitionTo(to, SagaType.PLACEMENT))
                            .as("%s -> %s", from, to).isInstanceOf(IllegalStateException.class);
                }
            }
        }
    }

    @Test
    void onlyAPlacementCanBeHandedOff() {
        assertThatThrownBy(() -> SagaStatus.RUNNING.transitionTo(SagaStatus.HANDED_OFF, SagaType.CANCELLATION))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> SagaStatus.SUSPENDED.transitionTo(SagaStatus.HANDED_OFF, SagaType.REFUND))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void finalSagaStatusesAreNotActive() {
        assertThat(EnumSet.allOf(SagaStatus.class).stream().filter(SagaStatus::isActive))
                .containsExactlyInAnyOrder(SagaStatus.RUNNING, SagaStatus.SUSPENDED);
    }

    private static final Set<String> STEP_LEGAL = Set.of("PENDING>IN_FLIGHT", "PENDING>NOT_REQUIRED",
            "IN_FLIGHT>IN_FLIGHT", "IN_FLIGHT>SUCCEEDED", "IN_FLIGHT>FAILED");

    @Test
    void stepStatusTransitionsAreExactlyThoseOfSection625() {
        for (StepStatus from : StepStatus.values()) {
            for (StepStatus to : StepStatus.values()) {
                if (STEP_LEGAL.contains(from + ">" + to)) {
                    assertThat(from.transitionTo(to)).isEqualTo(to);
                } else {
                    assertThatThrownBy(() -> from.transitionTo(to)).as("%s -> %s", from, to)
                            .isInstanceOf(IllegalStateException.class);
                }
            }
        }
        assertThat(EnumSet.allOf(StepStatus.class).stream().filter(StepStatus::isFinal))
                .containsExactlyInAnyOrder(StepStatus.SUCCEEDED, StepStatus.FAILED, StepStatus.NOT_REQUIRED);
    }

    /** The §5.2.2 handoff-trigger table, cell by cell. */
    private static final Map<OrderStatus, Set<Trigger>> HANDOFF_TABLE = Map.of(
            OrderStatus.PENDING, EnumSet.of(Trigger.CUSTOMER_CANCEL, Trigger.PRE_COMMIT_DEADLINE,
                    Trigger.RESERVE_ATTEMPTS_EXHAUSTED, Trigger.RESERVATION_EXPIRED, Trigger.RECONCILIATION_DECISION,
                    Trigger.OPERATOR_HANDOFF),
            OrderStatus.INVENTORY_RESERVED, EnumSet.of(Trigger.PAYMENT_DECLINED, Trigger.CUSTOMER_CANCEL,
                    Trigger.PRE_COMMIT_DEADLINE, Trigger.AUTHORIZE_ATTEMPTS_EXHAUSTED, Trigger.RESERVATION_EXPIRED,
                    Trigger.RECONCILIATION_DECISION, Trigger.OPERATOR_HANDOFF),
            OrderStatus.PAYMENT_AUTHORIZED, EnumSet.of(Trigger.COMMIT_FAILED, Trigger.INSUFFICIENT_LEASE,
                    Trigger.RECONCILIATION_DECISION, Trigger.OPERATOR_HANDOFF),
            OrderStatus.INVENTORY_COMMITTED, EnumSet.of(Trigger.CAPTURE_FAILED, Trigger.RECONCILIATION_DECISION,
                    Trigger.OPERATOR_HANDOFF));

    @Test
    void handoffIsAllowedExactlyForTheTriggerTable() {
        for (OrderStatus order : OrderStatus.values()) {
            for (Trigger trigger : Trigger.values()) {
                boolean allowed = HANDOFF_TABLE.getOrDefault(order, Set.of()).contains(trigger);
                assertThat(trigger.handsOffFrom(order)).as("%s from %s", trigger, order).isEqualTo(allowed);
                if (allowed) {
                    assertThatCode(() -> Succession.requireHandoff(order, SagaType.PLACEMENT, SagaStatus.RUNNING,
                            trigger)).doesNotThrowAnyException();
                    assertThatCode(() -> Succession.requireHandoff(order, SagaType.PLACEMENT, SagaStatus.SUSPENDED,
                            trigger)).doesNotThrowAnyException();
                } else {
                    assertThatThrownBy(() -> Succession.requireHandoff(order, SagaType.PLACEMENT, SagaStatus.RUNNING,
                            trigger)).isInstanceOf(IllegalStateException.class);
                }
            }
        }
    }

    @Test
    void onlyAnActivePlacementIsHandedOff() {
        for (SagaType type : SagaType.values()) {
            for (SagaStatus status : SagaStatus.values()) {
                boolean allowed = type == SagaType.PLACEMENT && status.isActive();
                if (allowed) {
                    assertThatCode(() -> Succession.requireHandoff(OrderStatus.PENDING, type, status,
                            Trigger.CUSTOMER_CANCEL)).doesNotThrowAnyException();
                } else {
                    assertThatThrownBy(() -> Succession.requireHandoff(OrderStatus.PENDING, type, status,
                            Trigger.CUSTOMER_CANCEL)).as("%s %s", type, status)
                            .isInstanceOf(IllegalStateException.class);
                }
            }
        }
    }

    @Test
    void sagaTypesCarryTheirPersistedTargets() {
        assertThat(SagaType.PLACEMENT.targetOutcome()).isEqualTo("CONFIRMED");
        assertThat(SagaType.CANCELLATION.targetOutcome()).isEqualTo("CANCELLED");
        assertThat(SagaType.REFUND.targetOutcome()).isEqualTo("REFUNDED");
    }

    @Test
    void stepCatalogueStagesAndParticipants() {
        assertThat(Step.FENCE_INVENTORY.stage()).isEqualTo(Step.Stage.FENCE_PARTICIPANTS);
        assertThat(Step.FENCE_PAYMENT.stage()).isEqualTo(Step.Stage.FENCE_PARTICIPANTS);
        assertThat(Step.fence(Step.Participant.INVENTORY)).isEqualTo(Step.FENCE_INVENTORY);
        assertThat(Step.fence(Step.Participant.PAYMENT)).isEqualTo(Step.FENCE_PAYMENT);
        assertThat(EnumSet.allOf(Step.class).stream().filter(Step::isCompensation)).containsExactlyInAnyOrder(
                Step.RELEASE_INVENTORY, Step.RESTOCK_INVENTORY, Step.VOID_PAYMENT, Step.REFUND_PAYMENT);
        assertThat(EnumSet.allOf(Step.class).stream().filter(Step::isPostCommit))
                .containsExactlyInAnyOrder(Step.COMMIT_INVENTORY, Step.CAPTURE_PAYMENT);
    }
}
