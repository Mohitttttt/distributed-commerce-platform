package com.dcp.order.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dcp.order.domain.IntentValidation.SagaIntent;
import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Invariants I1–I4, intent validation V1–V5, receipt proofs (§6.8.3.1) and the F30 budget. */
class ReconciliationRulesTest {

    @Nested
    class FinalStateInvariants {

        @ParameterizedTest(name = "{0} payment {1} reservation {2} -> {3}")
        @CsvSource({
                "CONFIRMED, CAPTURED,  COMMITTED, ''",
                "CONFIRMED, AUTHORIZED, COMMITTED, I1",
                "CONFIRMED, CAPTURED,  RESTOCKED, I1",
                "CANCELLED, -,         -,         ''",
                "CANCELLED, VOIDED,    RELEASED,  ''",
                "CANCELLED, REFUNDED,  RESTOCKED, ''",
                "CANCELLED, AUTHORIZED, RELEASED, I2",
                "CANCELLED, VOIDED,    COMMITTED, I2",
                "CANCELLED, REFUND_FAILED, RELEASED, I2",
                "REJECTED,  -,         FAILED,    ''",
                "REJECTED,  -,         -,         ''",
                "REJECTED,  DECLINED,  FAILED,    I3",
                "REJECTED,  -,         RESERVED,  I3",
                "REFUNDED,  REFUNDED,  RESTOCKED, ''",
                "REFUNDED,  REFUND_PENDING, RESTOCKED, I4",
                "REFUNDED,  REFUNDED,  COMMITTED, I4"})
        void holdsOrNamesTheViolatedInvariant(OrderStatus order, String payment, String reservation, String expected) {
            Optional<String> violated = Invariants.violated(order, "-".equals(payment) ? null : payment,
                    "-".equals(reservation) ? null : reservation);
            if (expected.isEmpty()) {
                assertThat(violated).isEmpty();
            } else {
                assertThat(violated).contains(expected);
            }
        }

        @Test
        void onlyFinalStatesHaveInvariants() {
            assertThatThrownBy(() -> Invariants.violated(OrderStatus.CANCELLING, null, null))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    class Intent {

        final UUID placementId = UUID.randomUUID();

        SagaIntent placement(SagaStatus status, Step.Stage stage) {
            return new SagaIntent(placementId, SagaType.PLACEMENT, Trigger.ORDER_PLACED, "CONFIRMED", status, stage,
                    null);
        }

        Map<Step, StepStatus> fenced(Object... more) {
            Map<Step, StepStatus> steps = new EnumMap<>(Step.class);
            steps.put(Step.FENCE_INVENTORY, StepStatus.SUCCEEDED);
            steps.put(Step.FENCE_PAYMENT, StepStatus.SUCCEEDED);
            for (int i = 0; i < more.length; i += 2) {
                steps.put((Step) more[i], (StepStatus) more[i + 1]);
            }
            return steps;
        }

        @Test
        void aCoherentSuspendedPlacementIsValid() {
            SagaIntent saga = placement(SagaStatus.SUSPENDED, Step.Stage.AUTHORIZE_PAYMENT);
            assertThat(IntentValidation.validate(placementId, List.of(saga), saga, null,
                    fenced(Step.RESERVE_INVENTORY, StepStatus.SUCCEEDED, Step.AUTHORIZE_PAYMENT, StepStatus.IN_FLIGHT),
                    OrderStatus.INVENTORY_RESERVED)).isEmpty();
        }

        @Test
        void v1TheCaseSagaMustBeTheOnlySuspendedSaga() {
            SagaIntent saga = placement(SagaStatus.SUSPENDED, Step.Stage.RESERVE_INVENTORY);
            SagaIntent other = new SagaIntent(UUID.randomUUID(), SagaType.CANCELLATION, Trigger.CUSTOMER_CANCEL,
                    "CANCELLED", SagaStatus.RUNNING, Step.Stage.FENCE_PARTICIPANTS, placementId);
            assertThat(IntentValidation.validate(placementId, List.of(saga, other), saga, null, fenced(),
                    OrderStatus.PENDING)).hasValueSatisfying(v -> assertThat(v).startsWith("V1"));
            SagaIntent running = placement(SagaStatus.RUNNING, Step.Stage.RESERVE_INVENTORY);
            assertThat(IntentValidation.validate(placementId, List.of(running), running, null, fenced(),
                    OrderStatus.PENDING)).hasValueSatisfying(v -> assertThat(v).startsWith("V1"));
        }

        @Test
        void v3TheOrderStateMustBelongToTheType() {
            SagaIntent saga = placement(SagaStatus.SUSPENDED, Step.Stage.RESERVE_INVENTORY);
            assertThat(IntentValidation.validateIntent(saga, null, fenced(), OrderStatus.CANCELLING))
                    .hasValueSatisfying(v -> assertThat(v).startsWith("V3"));
        }

        @Test
        void v4StepsMustFollowTheCatalogue() {
            SagaIntent saga = placement(SagaStatus.SUSPENDED, Step.Stage.COMMIT_INVENTORY);
            assertThat(IntentValidation.validateIntent(saga, null, fenced(Step.VOID_PAYMENT, StepStatus.PENDING),
                    OrderStatus.PAYMENT_AUTHORIZED)).hasValueSatisfying(v -> assertThat(v).startsWith("V4"));
            assertThat(IntentValidation.validateIntent(saga, null, fenced(Step.RESERVE_INVENTORY, StepStatus.FAILED,
                    Step.AUTHORIZE_PAYMENT, StepStatus.SUCCEEDED), OrderStatus.PAYMENT_AUTHORIZED))
                    .hasValueSatisfying(v -> assertThat(v).startsWith("V4"));
            Map<Step, StepStatus> unfenced = new EnumMap<>(Step.class);
            unfenced.put(Step.RESERVE_INVENTORY, StepStatus.SUCCEEDED);
            assertThat(IntentValidation.validateIntent(saga, null, unfenced, OrderStatus.PAYMENT_AUTHORIZED))
                    .hasValueSatisfying(v -> assertThat(v).contains("before both fences"));
        }

        @Test
        void v5ThePlacementStepMustMatchTheOrderState() {
            SagaIntent saga = placement(SagaStatus.SUSPENDED, Step.Stage.AUTHORIZE_PAYMENT);
            assertThat(IntentValidation.validateIntent(saga, null, fenced(Step.RESERVE_INVENTORY, StepStatus.SUCCEEDED,
                    Step.AUTHORIZE_PAYMENT, StepStatus.IN_FLIGHT), OrderStatus.INVENTORY_COMMITTED))
                    .hasValueSatisfying(v -> assertThat(v).startsWith("V5"));
        }

        @Test
        void aRepairOwnsTheFinalState() {
            SagaIntent predecessor = new SagaIntent(UUID.randomUUID(), SagaType.CANCELLATION, Trigger.CUSTOMER_CANCEL,
                    "CANCELLED", SagaStatus.COMPLETED, Step.Stage.COMPENSATE, placementId);
            SagaIntent repair = new SagaIntent(UUID.randomUUID(), SagaType.CANCELLATION, Trigger.INVARIANT_REPAIR,
                    "CANCELLED", SagaStatus.SUSPENDED, Step.Stage.COMPENSATE, predecessor.id());
            assertThat(IntentValidation.validateIntent(repair, predecessor, fenced(Step.VOID_PAYMENT,
                    StepStatus.IN_FLIGHT), OrderStatus.CANCELLED)).isEmpty();
            SagaIntent ordinary = new SagaIntent(UUID.randomUUID(), SagaType.CANCELLATION, Trigger.CUSTOMER_CANCEL,
                    "CANCELLED", SagaStatus.SUSPENDED, Step.Stage.COMPENSATE, placementId);
            SagaIntent handedOff = placement(SagaStatus.HANDED_OFF, Step.Stage.RESERVE_INVENTORY);
            assertThat(IntentValidation.validateIntent(ordinary, handedOff, fenced(), OrderStatus.CANCELLED))
                    .hasValueSatisfying(v -> assertThat(v).startsWith("V3"));
        }
    }

    @Nested
    class Receipts {

        static ParticipantView.Receipt receipt(String commandType, String outcome, String resultingState) {
            return new ParticipantView.Receipt(UUID.randomUUID(), 1, UUID.randomUUID(), "X", "k", commandType, outcome,
                    null, resultingState, 3);
        }

        @Test
        void aSuccessIsProvenOnlyWithAConsistentCurrentState() {
            assertThat(StepReceipts.proven(Step.CAPTURE_PAYMENT, receipt("CapturePayment", "PaymentCaptured",
                    "CAPTURED"), "CAPTURED")).contains(StepStatus.SUCCEEDED);
            assertThat(StepReceipts.proven(Step.CAPTURE_PAYMENT, receipt("CapturePayment", "PaymentCaptured",
                    "CAPTURED"), "REFUNDED")).as("a later refund").contains(StepStatus.SUCCEEDED);
            assertThat(StepReceipts.proven(Step.CAPTURE_PAYMENT, receipt("CapturePayment", "PaymentCaptured",
                    "CAPTURED"), "AUTHORIZED")).isEmpty();
            assertThat(StepReceipts.proven(Step.COMMIT_INVENTORY, receipt("CommitInventory", "InventoryCommitted",
                    "COMMITTED"), "RELEASED")).isEmpty();
        }

        @Test
        void aDefinitiveFailureIsProven() {
            assertThat(StepReceipts.proven(Step.AUTHORIZE_PAYMENT, receipt("AuthorizePayment", "PaymentDeclined",
                    "DECLINED"), "DECLINED")).contains(StepStatus.FAILED);
            assertThat(StepReceipts.proven(Step.REFUND_PAYMENT, receipt("RefundPayment", "PaymentRefundFailed",
                    "REFUND_FAILED"), "REFUND_FAILED")).contains(StepStatus.FAILED);
        }

        @Test
        void aStaleRejectionOrAnotherCommandProvesNothing() {
            assertThat(StepReceipts.proven(Step.CAPTURE_PAYMENT, receipt("CapturePayment", "StaleSagaCommandRejected",
                    "CAPTURED"), "CAPTURED")).isEmpty();
            assertThat(StepReceipts.proven(Step.CAPTURE_PAYMENT, receipt("AuthorizePayment", "PaymentAuthorized",
                    "AUTHORIZED"), "CAPTURED")).isEmpty();
            assertThat(StepReceipts.proven(Step.FENCE_PAYMENT, receipt("FenceOrder", "OrderFenced", null), null))
                    .isEmpty();
        }

        @Test
        void aReceiptMatchesOnlyItsExactGenerationSagaStepAndKey() {
            UUID saga = UUID.randomUUID();
            ParticipantView.Receipt exact = new ParticipantView.Receipt(UUID.randomUUID(), 4, saga, "CAPTURE_PAYMENT",
                    "op-1", "CapturePayment", "PaymentCaptured", null, "CAPTURED", 7);
            ParticipantView view = new ParticipantView(Step.Participant.PAYMENT, 4, saga, "CAPTURED", 7L, null, null,
                    List.of(), List.of(exact));
            assertThat(view.receiptFor(4, saga, Step.CAPTURE_PAYMENT, "op-1")).contains(exact);
            assertThat(view.receiptFor(3, saga, Step.CAPTURE_PAYMENT, "op-1")).isEmpty();
            assertThat(view.receiptFor(4, UUID.randomUUID(), Step.CAPTURE_PAYMENT, "op-1")).isEmpty();
            assertThat(view.receiptFor(4, saga, Step.CAPTURE_PAYMENT, "op-2")).isEmpty();
            assertThat(view.receiptFor(4, saga, Step.AUTHORIZE_PAYMENT, "op-1")).isEmpty();
        }
    }

    @Nested
    class Budget {

        @Test
        void backoffDoublesUpToTheCap() {
            ReconciliationBudget budget = new ReconciliationBudget(5, Duration.ofMinutes(1), Duration.ofMinutes(30), 3);
            assertThat(budget.backoff(1)).isEqualTo(Duration.ofMinutes(1));
            assertThat(budget.backoff(2)).isEqualTo(Duration.ofMinutes(2));
            assertThat(budget.backoff(5)).isEqualTo(Duration.ofMinutes(16));
            assertThat(budget.backoff(6)).isEqualTo(Duration.ofMinutes(30));
            assertThat(budget.backoff(1000)).isEqualTo(Duration.ofMinutes(30));
        }

        @Test
        void anInconsistentBudgetIsRejected() {
            assertThatThrownBy(() -> new ReconciliationBudget(0, Duration.ofMinutes(1), Duration.ofMinutes(30), 3))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new ReconciliationBudget(5, Duration.ofMinutes(10), Duration.ofMinutes(1), 3))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
