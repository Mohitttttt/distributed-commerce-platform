package com.dcp.order.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** §6.7 startup rules and lease threshold (R9, §6.7.2), and §6.2.5 compensation derivation. */
class TimingsAndCompensationTest {

    private static SagaTimings defaults() {
        return timings(Duration.ofMinutes(5), Duration.ofMinutes(5), Duration.ofDays(7), Duration.ofMinutes(2));
    }

    private static SagaTimings timings(Duration preCommit, Duration safetyMargin, Duration authorizationTtl,
                                       Duration claimTtl) {
        return new SagaTimings(Duration.ofSeconds(30), 3, preCommit, Duration.ofMinutes(30), Duration.ofHours(1),
                safetyMargin, Duration.ofSeconds(60), Duration.ofSeconds(2), authorizationTtl, claimTtl,
                Duration.ofSeconds(5));
    }

    @Test
    void theSpecifiedDefaultsAreValidAndRequire152Seconds() {
        SagaTimings timings = defaults();
        assertThat(timings.requiredCommitLease()).isEqualTo(Duration.ofSeconds(152));
        assertThat(timings.leaseAfterCreation()).isEqualTo(Duration.ofMinutes(10));
    }

    @Test
    void aSafetyMarginBelowTheRequiredCommitLeasePreventsStartup() {
        assertThatThrownBy(() -> timings(Duration.ofMinutes(5), Duration.ofSeconds(151), Duration.ofDays(7),
                Duration.ofMinutes(2))).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("safety-margin");
        timings(Duration.ofMinutes(5), Duration.ofSeconds(152), Duration.ofDays(7), Duration.ofMinutes(2));
    }

    @Test
    void aPreCommitDeadlineShorterThanTwiceTheStepBudgetPreventsStartup() {
        assertThatThrownBy(() -> timings(Duration.ofSeconds(179), Duration.ofMinutes(5), Duration.ofDays(7),
                Duration.ofMinutes(2))).hasMessageContaining("pre-commit-deadline");
        timings(Duration.ofSeconds(180), Duration.ofMinutes(5), Duration.ofDays(7), Duration.ofMinutes(2));
    }

    @Test
    void anAuthorizationTtlThatCannotOutliveTheLeaseAndResolutionWindowPreventsStartup() {
        // pre-commit 5 m + safety 5 m + resolution 30 m = 40 m: the TTL must be strictly longer.
        assertThatThrownBy(() -> timings(Duration.ofMinutes(5), Duration.ofMinutes(5), Duration.ofMinutes(40),
                Duration.ofMinutes(2))).hasMessageContaining("authorization-ttl");
        timings(Duration.ofMinutes(5), Duration.ofMinutes(5), Duration.ofMinutes(41), Duration.ofMinutes(2));
    }

    @Test
    void aClaimTtlNotAboveTwiceTheStatusQueryTimeoutPreventsStartup() {
        assertThatThrownBy(() -> timings(Duration.ofMinutes(5), Duration.ofMinutes(5), Duration.ofDays(7),
                Duration.ofSeconds(10))).hasMessageContaining("claim-ttl");
        timings(Duration.ofMinutes(5), Duration.ofMinutes(5), Duration.ofDays(7), Duration.ofSeconds(11));
    }

    @Test
    void theCommitLeaseCheckAtTheBoundary() {
        SagaTimings timings = defaults();
        Instant now = Instant.parse("2026-12-06T10:00:00Z");
        assertThat(timings.leaseSufficientForCommit(now.plusSeconds(151), now)).isFalse();
        assertThat(timings.leaseSufficientForCommit(now.plusSeconds(152), now)).isTrue();
        assertThat(timings.leaseSufficientForCommit(now.plusSeconds(153), now)).isTrue();
        assertThat(timings.leaseSufficientForCommit(now.minusSeconds(1), now)).isFalse();
    }

    @Test
    void compensationBackoffGrowsExponentiallyWithBoundedJitter() {
        SagaTimings timings = defaults();
        assertThat(timings.compensationBackoff(1, 0)).isEqualTo(Duration.ofSeconds(30));
        assertThat(timings.compensationBackoff(2, 0)).isEqualTo(Duration.ofSeconds(60));
        assertThat(timings.compensationBackoff(4, 0)).isEqualTo(Duration.ofSeconds(240));
        assertThat(timings.compensationBackoff(9, 0)).as("capped").isEqualTo(Duration.ofSeconds(240));
        assertThat(timings.compensationBackoff(1, 0.999)).isBetween(Duration.ofSeconds(30), Duration.ofSeconds(36));
    }

    // ---- §6.2.5 compensation derivation -----------------------------------------------------

    @Test
    void beforeAuthorizationOnlyTheReservationIsReleased() {
        CompensationPlan plan = CompensationPlan.derive(Map.of(Step.RESERVE_INVENTORY, StepStatus.SUCCEEDED), false,
                "RESERVED", null);
        assertThat(plan).isEqualTo(new CompensationPlan(Step.RELEASE_INVENTORY, null));
    }

    @Test
    void anIssuedAuthorizationIsVoidedEvenWithoutAReply() {
        CompensationPlan plan = CompensationPlan.derive(Map.of(Step.AUTHORIZE_PAYMENT, StepStatus.IN_FLIGHT), true,
                "RESERVED", null);
        assertThat(plan).isEqualTo(new CompensationPlan(Step.RELEASE_INVENTORY, Step.VOID_PAYMENT));
    }

    @Test
    void aCommittedReservationIsRestockedAndACapturedPaymentRefunded() {
        assertThat(CompensationPlan.derive(Map.of(Step.COMMIT_INVENTORY, StepStatus.SUCCEEDED), true, "COMMITTED",
                "AUTHORIZED")).isEqualTo(new CompensationPlan(Step.RESTOCK_INVENTORY, Step.VOID_PAYMENT));
        assertThat(CompensationPlan.derive(Map.of(Step.COMMIT_INVENTORY, StepStatus.SUCCEEDED,
                Step.CAPTURE_PAYMENT, StepStatus.SUCCEEDED), true, "COMMITTED", "CAPTURED"))
                .isEqualTo(new CompensationPlan(Step.RESTOCK_INVENTORY, Step.REFUND_PAYMENT));
    }

    @Test
    void aFenceSnapshotRevealsEffectsThePredecessorNeverSaw() {
        // F36: an old-generation commit and capture committed before the fence; their replies were lost.
        CompensationPlan plan = CompensationPlan.derive(Map.of(Step.COMMIT_INVENTORY, StepStatus.IN_FLIGHT,
                Step.CAPTURE_PAYMENT, StepStatus.IN_FLIGHT), true, "COMMITTED", "CAPTURED");
        assertThat(plan).isEqualTo(new CompensationPlan(Step.RESTOCK_INVENTORY, Step.REFUND_PAYMENT));
        assertThat(CompensationPlan.derive(Map.of(), false, null, "AUTHORIZED"))
                .isEqualTo(new CompensationPlan(Step.RELEASE_INVENTORY, Step.VOID_PAYMENT));
    }
}
