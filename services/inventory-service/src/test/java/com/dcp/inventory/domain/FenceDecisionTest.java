package com.dcp.inventory.domain;

import static org.assertj.core.api.Assertions.assertThat;

import com.dcp.inventory.domain.FenceDecision.Kind;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The fence protocol (PROJECT_SPEC.md §6.2.5, §6.3): exact predecessor, +1, idempotent by operation. */
class FenceDecisionTest {

    private static final UUID OP = UUID.randomUUID();
    private static final UUID OTHER_OP = UUID.randomUUID();

    @Test
    void acceptsTheExactSuccessorOfTheAcceptedGeneration() {
        assertThat(FenceDecision.decide(0, null, 0, 1, OP).kind()).isEqualTo(Kind.ACCEPT);
        assertThat(FenceDecision.decide(1, OTHER_OP, 1, 2, OP).kind()).isEqualTo(Kind.ACCEPT);
    }

    @Test
    void theSameFenceAgainIsADuplicate() {
        assertThat(FenceDecision.decide(2, OP, 1, 2, OP).kind()).isEqualTo(Kind.DUPLICATE);
    }

    @Test
    void theSameGenerationWithAnotherOperationIsRejected() {
        assertThat(FenceDecision.decide(2, OTHER_OP, 1, 2, OP))
                .isEqualTo(new FenceDecision(Kind.REJECT, FenceDecision.OPERATION_MISMATCH));
    }

    @Test
    void generationsAreNeverSkippedOrLowered() {
        assertThat(FenceDecision.decide(1, OTHER_OP, 1, 3, OP).reason()).isEqualTo(FenceDecision.INVALID_GENERATION);
        assertThat(FenceDecision.decide(1, OTHER_OP, 1, 1, OP).reason()).isEqualTo(FenceDecision.OPERATION_MISMATCH);
        assertThat(FenceDecision.decide(0, null, -1, 0, OP).reason()).isEqualTo(FenceDecision.INVALID_GENERATION);
    }

    @Test
    void aPredecessorOtherThanTheAcceptedGenerationIsAMismatch() {
        assertThat(FenceDecision.decide(3, OTHER_OP, 1, 2, OP).reason()).isEqualTo(FenceDecision.GENERATION_MISMATCH);
        assertThat(FenceDecision.decide(0, null, 1, 2, OP).reason()).isEqualTo(FenceDecision.GENERATION_MISMATCH);
        assertThat(FenceDecision.decide(1, OTHER_OP, 2, 3, OP).reason())
                .as("participant behind").isEqualTo(FenceDecision.GENERATION_MISMATCH);
    }
}
