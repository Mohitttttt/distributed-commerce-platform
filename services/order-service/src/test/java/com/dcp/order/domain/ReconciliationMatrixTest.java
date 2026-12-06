package com.dcp.order.domain;

import static org.assertj.core.api.Assertions.assertThat;

import com.dcp.order.domain.ReconciliationMatrix.Decision;
import com.dcp.order.domain.ReconciliationMatrix.Facts;
import com.dcp.order.domain.ReconciliationMatrix.Kind;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Every named cell of the §6.8.4 matrices, and the C3/C4 pre-checks. */
class ReconciliationMatrixTest {

    static final Set<Step> ALL_ISSUED = EnumSet.allOf(Step.class);

    static Facts facts(SagaType type, OrderStatus order, Map<Step, StepStatus> steps, String payment,
                       String reservation) {
        return new Facts(type, false, order, steps, ALL_ISSUED, payment, reservation, false, true, true, false);
    }

    static Map<Step, StepStatus> steps(Object... stepStatus) {
        Map<Step, StepStatus> map = new EnumMap<>(Step.class);
        for (int i = 0; i < stepStatus.length; i += 2) {
            map.put((Step) stepStatus[i], (StepStatus) stepStatus[i + 1]);
        }
        return map;
    }

    static String nullable(String value) {
        return "-".equals(value) ? null : value;
    }

    @Nested
    class Cancellation {

        @ParameterizedTest(name = "{0}: payment {1} × reservation {2}")
        @CsvSource({
                "X1,  -,              -,         COMPLETE,       ''",
                "X1,  DECLINED,       FAILED,    COMPLETE,       ''",
                "X1,  VOIDED,         RELEASED,  COMPLETE,       ''",
                "X1,  EXPIRED,        RESTOCKED, COMPLETE,       ''",
                "X2,  -,              RESERVED,  RESUME,         RELEASE_INVENTORY",
                "X3,  VOIDED,         COMMITTED, RESUME,         RESTOCK_INVENTORY",
                "X4,  AUTHORIZED,     EXPIRED,   RESUME,         VOID_PAYMENT",
                "X5,  AUTHORIZED,     RESERVED,  RESUME,         VOID_PAYMENT RELEASE_INVENTORY",
                "X6,  AUTHORIZED,     COMMITTED, RESUME,         VOID_PAYMENT RESTOCK_INVENTORY",
                "X7,  CAPTURED,       RESTOCKED, RESUME,         REFUND_PAYMENT",
                "X8,  CAPTURED,       RESERVED,  RESUME,         REFUND_PAYMENT RELEASE_INVENTORY",
                "X9,  CAPTURED,       COMMITTED, RESUME,         REFUND_PAYMENT RESTOCK_INVENTORY",
                "X10, REFUND_PENDING, -,         RESUME,         REFUND_PAYMENT",
                "X11, REFUND_PENDING, RESERVED,  RESUME,         REFUND_PAYMENT RELEASE_INVENTORY",
                "X12, REFUND_PENDING, COMMITTED, RESUME,         REFUND_PAYMENT RESTOCK_INVENTORY",
                "X13, REFUND_FAILED,  RELEASED,  AWAIT_OPERATOR, ''",
                "X14, REFUND_FAILED,  RESERVED,  AWAIT_OPERATOR, RELEASE_INVENTORY",
                "X15, REFUND_FAILED,  COMMITTED, AWAIT_OPERATOR, RESTOCK_INVENTORY",
                "X16, REFUNDED,       RESTOCKED, COMPLETE,       ''",
                "X17, REFUNDED,       RESERVED,  RESUME,         RELEASE_INVENTORY",
                "X18, REFUNDED,       COMMITTED, RESUME,         RESTOCK_INVENTORY"})
        void everyCell(String cell, String payment, String reservation, Kind kind, String commands) {
            Decision d = ReconciliationMatrix.decide(facts(SagaType.CANCELLATION, OrderStatus.CANCELLING, Map.of(),
                    nullable(payment), nullable(reservation)));
            assertThat(d.cell()).isEqualTo(cell);
            assertThat(d.kind()).isEqualTo(kind);
            assertThat(d.commands()).containsExactlyElementsOf(stepsOf(commands));
            if (kind == Kind.COMPLETE) {
                assertThat(d.outcome()).isEqualTo(OrderStatus.CANCELLED);
            }
            if (kind == Kind.AWAIT_OPERATOR) {
                assertThat(d.caseReason()).isEqualTo("REFUND_FAILED");
            }
        }
    }

    @Nested
    class Refund {

        @ParameterizedTest(name = "{0}: payment {1} × reservation {2}")
        @CsvSource({
                "Y1,  CAPTURED,       COMMITTED, RESUME,         REFUND_PAYMENT RESTOCK_INVENTORY",
                "Y2,  CAPTURED,       RESTOCKED, RESUME,         REFUND_PAYMENT",
                "Y3,  REFUND_PENDING, COMMITTED, RESUME,         REFUND_PAYMENT RESTOCK_INVENTORY",
                "Y4,  REFUND_PENDING, RESTOCKED, RESUME,         REFUND_PAYMENT",
                "Y5,  REFUND_FAILED,  COMMITTED, AWAIT_OPERATOR, RESTOCK_INVENTORY",
                "Y6,  REFUND_FAILED,  RESTOCKED, AWAIT_OPERATOR, ''",
                "Y7,  REFUNDED,       COMMITTED, RESUME,         RESTOCK_INVENTORY",
                "Y8,  REFUNDED,       RESTOCKED, COMPLETE,       ''",
                "Y9,  CAPTURED,       RESERVED,  CONFLICT,       ''",
                "Y9,  REFUNDED,       -,         CONFLICT,       ''",
                "Y9,  REFUND_PENDING, RELEASED,  CONFLICT,       ''",
                "Y10, AUTHORIZED,     COMMITTED, CONFLICT,       ''",
                "Y10, -,              COMMITTED, CONFLICT,       ''",
                "Y10, VOIDED,         RESTOCKED, CONFLICT,       ''"})
        void everyCell(String cell, String payment, String reservation, Kind kind, String commands) {
            Decision d = ReconciliationMatrix.decide(facts(SagaType.REFUND, OrderStatus.REFUND_PENDING, Map.of(),
                    nullable(payment), nullable(reservation)));
            assertThat(d.cell()).isEqualTo(cell);
            assertThat(d.kind()).isEqualTo(kind);
            assertThat(d.commands()).containsExactlyElementsOf(stepsOf(commands));
            if (kind == Kind.COMPLETE) {
                assertThat(d.outcome()).isEqualTo(OrderStatus.REFUNDED);
            }
            if (kind == Kind.CONFLICT) {
                assertThat(d.caseReason()).isEqualTo("INTENT_CONFLICT");
            }
        }
    }

    @Nested
    class Placement {

        Decision decide(OrderStatus order, Map<Step, StepStatus> steps, String payment, String reservation,
                        boolean deadlinePassed, boolean leaseSufficient) {
            return ReconciliationMatrix.decide(new Facts(SagaType.PLACEMENT, false, order, steps, ALL_ISSUED, payment,
                    reservation, deadlinePassed, leaseSufficient, true, false));
        }

        @Test
        void l1ResumesAnInFlightReserveBeforeTheDeadline() {
            Decision d = decide(OrderStatus.PENDING, steps(Step.RESERVE_INVENTORY, StepStatus.IN_FLIGHT), null, null,
                    false, true);
            assertThat(d.cell()).isEqualTo("L1");
            assertThat(d.kind()).isEqualTo(Kind.RESUME);
            assertThat(d.commands()).containsExactly(Step.RESERVE_INVENTORY);
            assertThat(d.orderAtApply()).isEqualTo(OrderStatus.PENDING);
        }

        @Test
        void l2HandsOffOtherwise() {
            assertThat(decide(OrderStatus.PENDING, steps(Step.RESERVE_INVENTORY, StepStatus.IN_FLIGHT), null, null,
                    true, true).cell()).isEqualTo("L2");
            assertThat(decide(OrderStatus.PENDING, steps(Step.RESERVE_INVENTORY, StepStatus.FAILED), null, null,
                    false, true).kind()).isEqualTo(Kind.HANDOFF);
        }

        @Test
        void l3AFinalPaymentWithoutReservationIsAConflict() {
            assertThat(decide(OrderStatus.PENDING, Map.of(), "DECLINED", null, false, true).cell()).isEqualTo("L3");
        }

        @Test
        void l4RejectsOnlyWhenAuthorizeWasNeverIssued() {
            Facts never = new Facts(SagaType.PLACEMENT, false, OrderStatus.PENDING,
                    steps(Step.RESERVE_INVENTORY, StepStatus.IN_FLIGHT), EnumSet.of(Step.RESERVE_INVENTORY), null,
                    "FAILED", false, true, true, false);
            Decision d = ReconciliationMatrix.decide(never);
            assertThat(d.cell()).isEqualTo("L4");
            assertThat(d.outcome()).isEqualTo(OrderStatus.REJECTED);
            assertThat(decide(OrderStatus.PENDING, Map.of(), null, "FAILED", false, true).cell()).isEqualTo("L5");
        }

        @Test
        void l6ResumesAuthorizeOnlyThroughAProvenReserve() {
            Decision d = decide(OrderStatus.PENDING, steps(Step.RESERVE_INVENTORY, StepStatus.SUCCEEDED,
                    Step.AUTHORIZE_PAYMENT, StepStatus.IN_FLIGHT), null, "RESERVED", false, true);
            assertThat(d.cell()).isEqualTo("L6");
            assertThat(d.commands()).containsExactly(Step.AUTHORIZE_PAYMENT);
            assertThat(d.orderAtApply()).isEqualTo(OrderStatus.INVENTORY_RESERVED);
            assertThat(decide(OrderStatus.PENDING, steps(Step.RESERVE_INVENTORY, StepStatus.IN_FLIGHT), null,
                    "RESERVED", false, true).kind()).isEqualTo(Kind.CONFLICT);
        }

        @Test
        void l7HandsOffAfterTheDeadlineOrAFinalPayment() {
            assertThat(decide(OrderStatus.INVENTORY_RESERVED, steps(Step.RESERVE_INVENTORY, StepStatus.SUCCEEDED),
                    null, "RESERVED", true, true).cell()).isEqualTo("L7");
            assertThat(decide(OrderStatus.INVENTORY_RESERVED, steps(Step.RESERVE_INVENTORY, StepStatus.SUCCEEDED),
                    "VOIDED", "RESERVED", false, true).cell()).isEqualTo("L7");
        }

        @Test
        void l8ToL11() {
            assertThat(decide(OrderStatus.PENDING, Map.of(), null, "EXPIRED", false, true).cell()).isEqualTo("L8");
            assertThat(decide(OrderStatus.PENDING, Map.of(), "VOIDED", "COMMITTED", false, true).cell()).isEqualTo("L9");
            assertThat(decide(OrderStatus.PENDING, Map.of(), "DECLINED", "COMMITTED", false, true).cell())
                    .isEqualTo("L10");
            assertThat(decide(OrderStatus.PENDING, Map.of(), null, "RESTOCKED", false, true).cell()).isEqualTo("L11");
        }

        @Test
        void l12ToL18() {
            assertThat(decide(OrderStatus.PENDING, Map.of(), "AUTHORIZED", null, false, true).cell()).isEqualTo("L12");
            Map<Step, StepStatus> authorized = steps(Step.RESERVE_INVENTORY, StepStatus.SUCCEEDED,
                    Step.AUTHORIZE_PAYMENT, StepStatus.SUCCEEDED);
            Decision l13 = decide(OrderStatus.INVENTORY_RESERVED, authorized, "AUTHORIZED", "RESERVED", false, true);
            assertThat(l13.cell()).isEqualTo("L13");
            assertThat(l13.orderAtApply()).isEqualTo(OrderStatus.PAYMENT_AUTHORIZED);
            assertThat(l13.commands()).containsExactly(Step.COMMIT_INVENTORY);
            Map<Step, StepStatus> commitIssued = new EnumMap<>(authorized);
            commitIssued.put(Step.COMMIT_INVENTORY, StepStatus.IN_FLIGHT);
            assertThat(decide(OrderStatus.PAYMENT_AUTHORIZED, commitIssued, "AUTHORIZED", "RESERVED", true, false)
                    .cell()).as("never compensate a possibly pending commit").isEqualTo("L14");
            assertThat(decide(OrderStatus.PAYMENT_AUTHORIZED, authorized, "AUTHORIZED", "RESERVED", false, false)
                    .cell()).isEqualTo("L15");
            assertThat(decide(OrderStatus.PAYMENT_AUTHORIZED, authorized, "AUTHORIZED", "RESERVED", true, true)
                    .cell()).isEqualTo("L15");
            assertThat(decide(OrderStatus.PAYMENT_AUTHORIZED, authorized, "AUTHORIZED", "RELEASED", false, true)
                    .cell()).isEqualTo("L16");
            Map<Step, StepStatus> committed = new EnumMap<>(authorized);
            committed.put(Step.COMMIT_INVENTORY, StepStatus.SUCCEEDED);
            Decision l17 = decide(OrderStatus.PAYMENT_AUTHORIZED, committed, "AUTHORIZED", "COMMITTED", false, true);
            assertThat(l17.cell()).isEqualTo("L17");
            assertThat(l17.commands()).containsExactly(Step.CAPTURE_PAYMENT);
            assertThat(l17.orderAtApply()).isEqualTo(OrderStatus.INVENTORY_COMMITTED);
            assertThat(decide(OrderStatus.PAYMENT_AUTHORIZED, authorized, "AUTHORIZED", "COMMITTED", false, true)
                    .kind()).as("commit not proven").isEqualTo(Kind.CONFLICT);
            assertThat(decide(OrderStatus.PAYMENT_AUTHORIZED, Map.of(), "AUTHORIZED", "RESTOCKED", false, true).cell())
                    .isEqualTo("L18");
        }

        @Test
        void l19ToL23() {
            assertThat(decide(OrderStatus.PAYMENT_AUTHORIZED, Map.of(), "CAPTURED", "RESERVED", false, true).cell())
                    .isEqualTo("L19");
            Map<Step, StepStatus> all = steps(Step.RESERVE_INVENTORY, StepStatus.SUCCEEDED, Step.AUTHORIZE_PAYMENT,
                    StepStatus.SUCCEEDED, Step.COMMIT_INVENTORY, StepStatus.SUCCEEDED, Step.CAPTURE_PAYMENT,
                    StepStatus.SUCCEEDED);
            Decision l20 = decide(OrderStatus.INVENTORY_COMMITTED, all, "CAPTURED", "COMMITTED", false, true);
            assertThat(l20.cell()).isEqualTo("L20");
            assertThat(l20.outcome()).isEqualTo(OrderStatus.CONFIRMED);
            Facts mismatch = new Facts(SagaType.PLACEMENT, false, OrderStatus.INVENTORY_COMMITTED, all, ALL_ISSUED,
                    "CAPTURED", "COMMITTED", false, true, false, false);
            assertThat(ReconciliationMatrix.decide(mismatch).cell()).isEqualTo("L21");
            Facts otherSaga = new Facts(SagaType.PLACEMENT, false, OrderStatus.INVENTORY_COMMITTED, all, ALL_ISSUED,
                    "CAPTURED", "COMMITTED", false, true, true, true);
            assertThat(ReconciliationMatrix.decide(otherSaga).cell()).isEqualTo("L21");
            Map<Step, StepStatus> captureInFlight = new EnumMap<>(all);
            captureInFlight.put(Step.CAPTURE_PAYMENT, StepStatus.IN_FLIGHT);
            assertThat(decide(OrderStatus.INVENTORY_COMMITTED, captureInFlight, "CAPTURED", "COMMITTED", false, true)
                    .cell()).as("capture not proven by a receipt").isEqualTo("L21");
            assertThat(decide(OrderStatus.INVENTORY_COMMITTED, Map.of(), "CAPTURED", "RESTOCKED", false, true).cell())
                    .isEqualTo("L22");
            assertThat(decide(OrderStatus.INVENTORY_COMMITTED, Map.of(), "REFUNDED", "COMMITTED", false, true).cell())
                    .isEqualTo("L23");
        }

        @Test
        void resumeNeverMovesTheOrderBackwards() {
            Decision d = decide(OrderStatus.INVENTORY_COMMITTED, steps(Step.RESERVE_INVENTORY, StepStatus.SUCCEEDED,
                    Step.AUTHORIZE_PAYMENT, StepStatus.IN_FLIGHT), null, "RESERVED", false, true);
            assertThat(d.kind()).isEqualTo(Kind.CONFLICT);
            assertThat(d.cell()).isEqualTo("L6:order-ahead");
        }
    }

    @Nested
    class PreChecks {

        @Test
        void c3VoidSucceededButPaymentStillAuthorized() {
            Decision d = ReconciliationMatrix.decide(facts(SagaType.CANCELLATION, OrderStatus.CANCELLING,
                    steps(Step.VOID_PAYMENT, StepStatus.SUCCEEDED), "AUTHORIZED", "RELEASED"));
            assertThat(d.cell()).isEqualTo("C3:VOID_PAYMENT");
            assertThat(d.caseReason()).isEqualTo("INTENT_CONFLICT");
        }

        @Test
        void c3RestockSucceededButReservationCommitted() {
            assertThat(ReconciliationMatrix.decide(facts(SagaType.REFUND, OrderStatus.REFUND_PENDING,
                    steps(Step.RESTOCK_INVENTORY, StepStatus.SUCCEEDED), "CAPTURED", "COMMITTED")).cell())
                    .isEqualTo("C3:RESTOCK_INVENTORY");
        }

        @Test
        void c3CaptureSucceededButPaymentOnlyAuthorized() {
            assertThat(ReconciliationMatrix.decide(facts(SagaType.PLACEMENT, OrderStatus.INVENTORY_COMMITTED,
                    steps(Step.CAPTURE_PAYMENT, StepStatus.SUCCEEDED), "AUTHORIZED", "COMMITTED")).cell())
                    .isEqualTo("C3:CAPTURE_PAYMENT");
        }

        @Test
        void c4PaymentWithoutAnyAuthorize() {
            Facts f = new Facts(SagaType.CANCELLATION, false, OrderStatus.CANCELLING, Map.of(),
                    EnumSet.of(Step.RESERVE_INVENTORY), "AUTHORIZED", "RESERVED", false, true, true, false);
            assertThat(ReconciliationMatrix.decide(f).cell()).isEqualTo("C4:payment-without-authorize");
        }

        @Test
        void c4RefundStateWithoutARefundStepInAnySaga() {
            Facts f = new Facts(SagaType.CANCELLATION, false, OrderStatus.CANCELLING, Map.of(),
                    EnumSet.of(Step.RESERVE_INVENTORY, Step.AUTHORIZE_PAYMENT, Step.CAPTURE_PAYMENT,
                            Step.COMMIT_INVENTORY), "REFUNDED", "COMMITTED", false, true, true, false);
            assertThat(ReconciliationMatrix.decide(f).cell()).isEqualTo("C4:refund-without-command");
        }

        @Test
        void c4VoidTombstoneWithoutAuthorizeIsNotAnEffect() {
            Facts f = new Facts(SagaType.CANCELLATION, false, OrderStatus.CANCELLING, Map.of(),
                    EnumSet.of(Step.VOID_PAYMENT, Step.RELEASE_INVENTORY), "VOIDED", "RELEASED", false, true, true,
                    false);
            assertThat(ReconciliationMatrix.decide(f).cell()).isEqualTo("X1");
        }
    }

    @Test
    void snapshotDerivationAppliesTheTypesMatrix() {
        Decision d = ReconciliationMatrix.fromSnapshots(SagaType.CANCELLATION, true, OrderStatus.CANCELLED,
                "CAPTURED", "COMMITTED");
        assertThat(d.cell()).isEqualTo("X9");
        assertThat(d.commands()).containsExactly(Step.REFUND_PAYMENT, Step.RESTOCK_INVENTORY);
        assertThat(ReconciliationMatrix.fromSnapshots(SagaType.REFUND, true, OrderStatus.REFUNDED, "REFUNDED",
                "COMMITTED").commands()).containsExactly(Step.RESTOCK_INVENTORY);
    }

    static List<Step> stepsOf(String commands) {
        List<Step> steps = new ArrayList<>();
        if (commands != null && !commands.isBlank()) {
            Arrays.stream(commands.trim().split("\\s+")).map(Step::valueOf).forEach(steps::add);
        }
        return steps;
    }
}
