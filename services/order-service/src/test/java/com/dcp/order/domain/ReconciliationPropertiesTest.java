package com.dcp.order.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import com.dcp.order.domain.ReconciliationMatrix.Decision;
import com.dcp.order.domain.ReconciliationMatrix.Facts;
import com.dcp.order.domain.ReconciliationMatrix.Kind;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * Property tests for the §6.8.4 intent rules (Phase 5 exit criterion). jqwik is not an approved
 * dependency (ADR-0001), so each property is checked twice: by exhaustive enumeration of the whole
 * finite input space that matters (every payment state × reservation state × step status
 * combination × flag), and by seeded-random sampling that also varies the issued-step history
 * (seed printed on failure, ADR-0008).
 */
class ReconciliationPropertiesTest {

    static final String[] PAYMENTS = {null, "DECLINED", "VOIDED", "EXPIRED", "AUTHORIZED", "CAPTURED",
            "REFUND_PENDING", "REFUND_FAILED", "REFUNDED"};
    static final String[] RESERVATIONS = {null, "FAILED", "RESERVED", "RELEASED", "EXPIRED", "COMMITTED",
            "RESTOCKED"};
    static final StepStatus[] STATUSES = {null, StepStatus.PENDING, StepStatus.IN_FLIGHT, StepStatus.SUCCEEDED,
            StepStatus.FAILED};

    static final Map<SagaType, List<Step>> BUSINESS = Map.of(
            SagaType.PLACEMENT, List.of(Step.RESERVE_INVENTORY, Step.AUTHORIZE_PAYMENT, Step.COMMIT_INVENTORY,
                    Step.CAPTURE_PAYMENT),
            SagaType.CANCELLATION, List.of(Step.RELEASE_INVENTORY, Step.RESTOCK_INVENTORY, Step.VOID_PAYMENT,
                    Step.REFUND_PAYMENT),
            SagaType.REFUND, List.of(Step.REFUND_PAYMENT, Step.RESTOCK_INVENTORY));

    static final Map<SagaType, List<OrderStatus>> OWNED = Map.of(
            SagaType.PLACEMENT, List.of(OrderStatus.PENDING, OrderStatus.INVENTORY_RESERVED,
                    OrderStatus.PAYMENT_AUTHORIZED, OrderStatus.INVENTORY_COMMITTED),
            SagaType.CANCELLATION, List.of(OrderStatus.CANCELLING, OrderStatus.CANCELLED),
            SagaType.REFUND, List.of(OrderStatus.REFUND_PENDING, OrderStatus.REFUNDED));

    static final List<OrderStatus> FORWARD = List.of(OrderStatus.PENDING, OrderStatus.INVENTORY_RESERVED,
            OrderStatus.PAYMENT_AUTHORIZED, OrderStatus.INVENTORY_COMMITTED);

    /** The properties every decision must satisfy. */
    static void check(Facts f, Decision d) {
        Supplier<String> where = () -> f + " -> " + d;
        assertThat(d.cell()).as(where).isNotBlank();
        // Only L20 yields CONFIRMED, and only for a placement whose capture and commit are proven.
        if (d.outcome() == OrderStatus.CONFIRMED) {
            assertThat(f.type()).as(where).isEqualTo(SagaType.PLACEMENT);
            assertThat(d.cell()).as(where).isEqualTo("L20");
            assertThat(f.steps().get(Step.CAPTURE_PAYMENT)).as(where).isEqualTo(StepStatus.SUCCEEDED);
            assertThat(f.steps().get(Step.COMMIT_INVENTORY)).as(where).isEqualTo(StepStatus.SUCCEEDED);
            assertThat(f.payment()).as(where).isEqualTo("CAPTURED");
            assertThat(f.reservation()).as(where).isEqualTo("COMMITTED");
            assertThat(f.captureMatchesOrder() && !f.otherSagaExisted()).as(where).isTrue();
        }
        // A CANCELLATION never yields CONFIRMED, REFUND_PENDING or REFUNDED; a REFUND never CONFIRMED or
        // CANCELLING/CANCELLED.
        switch (f.type()) {
            case CANCELLATION -> {
                assertThat(d.outcome()).as(where).isIn(null, OrderStatus.CANCELLED);
                assertThat(d.kind()).as(where).isNotEqualTo(Kind.HANDOFF);
            }
            case REFUND -> {
                assertThat(d.outcome()).as(where).isIn(null, OrderStatus.REFUNDED);
                assertThat(d.kind()).as(where).isNotEqualTo(Kind.HANDOFF);
            }
            case PLACEMENT -> {
                assertThat(d.outcome()).as(where).isIn(null, OrderStatus.CONFIRMED, OrderStatus.REJECTED);
                assertThat(d.kind()).as(where).isNotEqualTo(Kind.AWAIT_OPERATOR);
                for (Step command : d.commands()) {
                    // Placement never compensates and never refunds.
                    assertThat(BUSINESS.get(SagaType.PLACEMENT)).as(where).contains(command);
                }
                if (d.kind() == Kind.RESUME) {
                    // "Resume at X" only moves forward (§6.8.4).
                    assertThat(FORWARD.indexOf(d.orderAtApply())).as(where)
                            .isGreaterThanOrEqualTo(FORWARD.indexOf(f.order()));
                    assertThat(d.commands()).as(where).hasSize(1);
                }
            }
        }
        // Commands belong to the saga type; conflicts and completions issue nothing.
        assertThat(BUSINESS.get(f.type())).as(where).containsAll(d.commands());
        if (d.kind() == Kind.CONFLICT || d.kind() == Kind.COMPLETE || d.kind() == Kind.HANDOFF) {
            assertThat(d.commands()).as(where).isEmpty();
        }
        // Refund-type commands only while funds are held: no refund for P0/PA, no void after capture.
        if (d.commands().contains(Step.REFUND_PAYMENT)) {
            assertThat(f.payment()).as(where).isIn("CAPTURED", "REFUND_PENDING");
        }
        if (d.commands().contains(Step.VOID_PAYMENT)) {
            assertThat(f.payment()).as(where).isEqualTo("AUTHORIZED");
        }
        if (d.commands().contains(Step.RESTOCK_INVENTORY)) {
            assertThat(f.reservation()).as(where).isEqualTo("COMMITTED");
        }
        if (d.commands().contains(Step.RELEASE_INVENTORY)) {
            assertThat(f.reservation()).as(where).isEqualTo("RESERVED");
        }
        // Pre-checks dominate: a contradicted step or unissued effect is always a conflict.
        if (ReconciliationMatrix.contradictedStep(f) != null || ReconciliationMatrix.unissuedEffect(f) != null) {
            assertThat(d.kind()).as(where).isEqualTo(Kind.CONFLICT);
            assertThat(d.cell()).as(where).startsWith("C");
        }
        // Deterministic: the same facts give the same decision.
        assertThat(ReconciliationMatrix.decide(f)).as(where).isEqualTo(d);
    }

    @Test
    void exhaustiveOverEveryStateAndStepCombination() {
        long checked = 0;
        long confirmed = 0;
        for (SagaType type : SagaType.values()) {
            List<Step> business = BUSINESS.get(type);
            int combinations = (int) Math.pow(STATUSES.length, business.size());
            for (OrderStatus order : OWNED.get(type)) {
                for (int combination = 0; combination < combinations; combination++) {
                    Map<Step, StepStatus> steps = new EnumMap<>(Step.class);
                    int rest = combination;
                    for (Step step : business) {
                        StepStatus status = STATUSES[rest % STATUSES.length];
                        rest /= STATUSES.length;
                        if (status != null) {
                            steps.put(step, status);
                        }
                    }
                    for (String payment : PAYMENTS) {
                        for (String reservation : RESERVATIONS) {
                            for (int flags = 0; flags < 16; flags++) {
                                Facts f = new Facts(type, order.isTerminal(), order, steps, EnumSet.allOf(Step.class),
                                        payment, reservation, (flags & 1) != 0, (flags & 2) != 0, (flags & 4) != 0,
                                        (flags & 8) != 0);
                                Decision d = ReconciliationMatrix.decide(f);
                                check(f, d);
                                checked++;
                                confirmed += d.outcome() == OrderStatus.CONFIRMED ? 1 : 0;
                            }
                        }
                    }
                }
            }
        }
        assertThat(checked).isGreaterThan(1_000_000);
        assertThat(confirmed).as("L20 is reachable").isPositive();
    }

    @Test
    void everyCellOfEveryMatrixIsReachable() {
        Set<String> seen = new java.util.TreeSet<>();
        Random random = new Random(20261206L);
        for (int i = 0; i < 400_000; i++) {
            Facts f = randomFacts(random);
            seen.add(ReconciliationMatrix.decide(f).cell().split(":")[0]);
        }
        List<String> expected = new ArrayList<>();
        for (int i = 1; i <= 23; i++) {
            expected.add("L" + i);
        }
        for (int i = 1; i <= 18; i++) {
            expected.add("X" + i);
        }
        for (int i = 1; i <= 10; i++) {
            expected.add("Y" + i);
        }
        expected.addAll(List.of("C3", "C4"));
        assertThat(seen).containsAll(expected);
    }

    @Test
    void seededRandomFactsWithPartialHistories() {
        long seed = Long.getLong("dcp.property.seed", System.nanoTime());
        Random random = new Random(seed);
        for (int i = 0; i < 200_000; i++) {
            Facts f = randomFacts(random);
            try {
                check(f, ReconciliationMatrix.decide(f));
            } catch (AssertionError e) {
                fail("Property failed with -Ddcp.property.seed=" + seed + " at sample " + i + ": " + e.getMessage(), e);
            }
        }
    }

    static Facts randomFacts(Random random) {
        SagaType type = SagaType.values()[random.nextInt(SagaType.values().length)];
        List<OrderStatus> owned = OWNED.get(type);
        OrderStatus order = owned.get(random.nextInt(owned.size()));
        Map<Step, StepStatus> steps = new EnumMap<>(Step.class);
        for (Step step : BUSINESS.get(type)) {
            StepStatus status = STATUSES[random.nextInt(STATUSES.length)];
            if (status != null) {
                steps.put(step, status);
            }
        }
        Set<Step> issued = EnumSet.noneOf(Step.class);
        // Mostly full histories (so matrix cells are reached), sometimes partial ones (C4).
        boolean full = random.nextInt(4) != 0;
        for (Step step : Step.values()) {
            if (full || random.nextBoolean() || steps.containsKey(step)) {
                issued.add(step);
            }
        }
        return new Facts(type, order.isTerminal(), order, steps, issued,
                PAYMENTS[random.nextInt(PAYMENTS.length)], RESERVATIONS[random.nextInt(RESERVATIONS.length)],
                random.nextBoolean(), random.nextBoolean(), random.nextInt(5) != 0, random.nextInt(5) == 0);
    }

    @Test
    void intentValidationNeverAcceptsAForeignSuccession() {
        // Exhaustive over type × trigger × predecessor (type, status, absent): V2 accepts exactly the
        // successions of §6.2.2.
        UUID predecessorId = UUID.randomUUID();
        int accepted = 0;
        for (SagaType type : SagaType.values()) {
            for (Trigger trigger : Trigger.values()) {
                for (SagaType predecessorType : SagaType.values()) {
                    for (SagaStatus predecessorStatus : SagaStatus.values()) {
                        for (boolean hasPredecessor : new boolean[] {true, false}) {
                            IntentValidation.SagaIntent predecessor = hasPredecessor ? new IntentValidation.SagaIntent(
                                    predecessorId, predecessorType, Trigger.ORDER_PLACED,
                                    predecessorType.targetOutcome(), predecessorStatus, Step.Stage.CAPTURE_PAYMENT,
                                    null) : null;
                            IntentValidation.SagaIntent saga = new IntentValidation.SagaIntent(UUID.randomUUID(), type,
                                    trigger, type.targetOutcome(), SagaStatus.SUSPENDED, Step.Stage.FENCE_PARTICIPANTS,
                                    hasPredecessor ? predecessorId : null);
                            boolean valid = IntentValidation.intentAndSuccession(saga, predecessor).isEmpty();
                            if (!valid) {
                                continue;
                            }
                            accepted++;
                            switch (type) {
                                case PLACEMENT -> assertThat(trigger).isEqualTo(Trigger.ORDER_PLACED);
                                case CANCELLATION -> {
                                    assertThat(hasPredecessor).isTrue();
                                    assertThat(trigger).isNotIn(Trigger.ORDER_PLACED, Trigger.ADMIN_REFUND);
                                    if (trigger == Trigger.OPERATOR_ASSIGNED) {
                                        assertThat(predecessorStatus).isEqualTo(SagaStatus.QUARANTINED);
                                    } else if (trigger == Trigger.INVARIANT_REPAIR) {
                                        assertThat(predecessorStatus).isEqualTo(SagaStatus.COMPLETED);
                                    } else {
                                        assertThat(predecessorType).isEqualTo(SagaType.PLACEMENT);
                                        assertThat(predecessorStatus).isEqualTo(SagaStatus.HANDED_OFF);
                                    }
                                }
                                case REFUND -> {
                                    assertThat(trigger).isIn(Trigger.ADMIN_REFUND, Trigger.INVARIANT_REPAIR,
                                            Trigger.OPERATOR_ASSIGNED);
                                    if (trigger == Trigger.ADMIN_REFUND) {
                                        assertThat(predecessorType).isEqualTo(SagaType.PLACEMENT);
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        assertThat(accepted).isPositive();
    }

    @Test
    void anInconsistentTargetIsNeverValid() {
        for (SagaType type : SagaType.values()) {
            for (String target : Arrays.asList("CONFIRMED", "CANCELLED", "REFUNDED", "REJECTED", null)) {
                if (type.targetOutcome().equals(target)) {
                    continue;
                }
                IntentValidation.SagaIntent saga = new IntentValidation.SagaIntent(UUID.randomUUID(), type,
                        Trigger.ORDER_PLACED, target, SagaStatus.SUSPENDED, Step.Stage.FENCE_PARTICIPANTS, null);
                assertThat(IntentValidation.intentAndSuccession(saga, null)).isPresent();
            }
        }
    }
}
