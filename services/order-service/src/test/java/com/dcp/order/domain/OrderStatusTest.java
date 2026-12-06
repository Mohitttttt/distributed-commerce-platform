package com.dcp.order.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.EnumSet;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** §5.2 order state machine and the §5.2.1 ownership matrix, exhaustively. */
class OrderStatusTest {

    /** Every saga-driven transition of the §5.2 diagram (handoff and refund succession are separate). */
    private static final Set<String> LEGAL = Set.of(
            "PENDING>INVENTORY_RESERVED", "PENDING>REJECTED", "INVENTORY_RESERVED>PAYMENT_AUTHORIZED",
            "PAYMENT_AUTHORIZED>INVENTORY_COMMITTED", "INVENTORY_COMMITTED>CONFIRMED", "CANCELLING>CANCELLED",
            "REFUND_PENDING>REFUNDED");

    @Test
    void exactlyTheDiagramsTransitionsAreLegalForTheOwningSaga() {
        for (OrderStatus from : OrderStatus.values()) {
            for (OrderStatus to : OrderStatus.values()) {
                boolean legal = LEGAL.contains(from + ">" + to);
                for (SagaType actor : SagaType.values()) {
                    if (legal && actor == from.owner()) {
                        assertThat(from.transitionTo(to, actor)).isEqualTo(to);
                    } else {
                        assertThatThrownBy(() -> from.transitionTo(to, actor))
                                .as("%s -> %s by %s", from, to, actor).isInstanceOf(IllegalStateException.class);
                    }
                }
            }
        }
    }

    @Test
    void theOwnedStateSetsAreDisjointAndCoverAllTenStates() {
        Set<OrderStatus> placement = EnumSet.noneOf(OrderStatus.class);
        Set<OrderStatus> cancellation = EnumSet.noneOf(OrderStatus.class);
        Set<OrderStatus> refund = EnumSet.noneOf(OrderStatus.class);
        for (OrderStatus status : OrderStatus.values()) {
            switch (status.owner()) {
                case PLACEMENT -> placement.add(status);
                case CANCELLATION -> cancellation.add(status);
                case REFUND -> refund.add(status);
            }
        }
        assertThat(placement).containsExactlyInAnyOrder(OrderStatus.PENDING, OrderStatus.INVENTORY_RESERVED,
                OrderStatus.PAYMENT_AUTHORIZED, OrderStatus.INVENTORY_COMMITTED, OrderStatus.CONFIRMED,
                OrderStatus.REJECTED);
        assertThat(cancellation).containsExactlyInAnyOrder(OrderStatus.CANCELLING, OrderStatus.CANCELLED);
        assertThat(refund).containsExactlyInAnyOrder(OrderStatus.REFUND_PENDING, OrderStatus.REFUNDED);
        assertThat(OrderStatus.values()).hasSize(10);
    }

    @Test
    void nothingLeadsToConfirmedExceptCommittedInventoryUnderPlacement() {
        for (OrderStatus from : OrderStatus.values()) {
            for (SagaType actor : SagaType.values()) {
                if (from == OrderStatus.INVENTORY_COMMITTED && actor == SagaType.PLACEMENT) {
                    continue;
                }
                assertThatThrownBy(() -> from.transitionTo(OrderStatus.CONFIRMED, actor))
                        .isInstanceOf(IllegalStateException.class);
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"REJECTED", "CANCELLED", "REFUNDED"})
    void terminalStatesHaveNoExit(OrderStatus terminal) {
        assertThat(terminal.isTerminal()).isTrue();
        for (OrderStatus to : OrderStatus.values()) {
            assertThatThrownBy(() -> terminal.transitionTo(to, terminal.owner()))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void handoffSourcesAreTheFourNonFinalPlacementStates() {
        assertThat(OrderStatus.HANDOFF_SOURCES).containsExactlyInAnyOrder(OrderStatus.PENDING,
                OrderStatus.INVENTORY_RESERVED, OrderStatus.PAYMENT_AUTHORIZED, OrderStatus.INVENTORY_COMMITTED);
    }
}
