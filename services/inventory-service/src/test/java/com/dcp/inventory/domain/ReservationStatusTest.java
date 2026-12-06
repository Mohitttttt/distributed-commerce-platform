package com.dcp.inventory.domain;

import static com.dcp.inventory.domain.ReservationStatus.COMMITTED;
import static com.dcp.inventory.domain.ReservationStatus.EXPIRED;
import static com.dcp.inventory.domain.ReservationStatus.FAILED;
import static com.dcp.inventory.domain.ReservationStatus.RELEASED;
import static com.dcp.inventory.domain.ReservationStatus.RESERVED;
import static com.dcp.inventory.domain.ReservationStatus.RESTOCKED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.EnumSet;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** The reservation state machine of PROJECT_SPEC.md §5.4: every legal and every illegal transition. */
class ReservationStatusTest {

    @Test
    void legalTransitions() {
        assertThat(RESERVED.commit()).isEqualTo(COMMITTED);
        assertThat(RESERVED.release()).isEqualTo(RELEASED);
        assertThat(RESERVED.expire()).isEqualTo(EXPIRED);
        assertThat(COMMITTED.restock()).isEqualTo(RESTOCKED);
    }

    @ParameterizedTest
    @EnumSource(value = ReservationStatus.class, names = "RESERVED", mode = EnumSource.Mode.EXCLUDE)
    void onlyAReservedReservationCanBeCommittedReleasedOrExpired(ReservationStatus status) {
        for (UnaryOperator<ReservationStatus> transition : java.util.List.<UnaryOperator<ReservationStatus>>of(
                ReservationStatus::commit, ReservationStatus::release, ReservationStatus::expire)) {
            assertThatThrownBy(() -> transition.apply(status)).isInstanceOf(IllegalStateException.class);
        }
    }

    @ParameterizedTest
    @EnumSource(value = ReservationStatus.class, names = "COMMITTED", mode = EnumSource.Mode.EXCLUDE)
    void onlyACommittedReservationCanBeRestocked(ReservationStatus status) {
        assertThatThrownBy(status::restock).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void finalStatesAndReleaseNoOps() {
        assertThat(EnumSet.allOf(ReservationStatus.class).stream().filter(ReservationStatus::isFinal))
                .containsExactlyInAnyOrder(FAILED, RELEASED, EXPIRED, RESTOCKED);
        assertThat(COMMITTED.releaseIsNoOp()).as("committed stock is never released").isFalse();
        assertThat(RESERVED.releaseIsNoOp()).isFalse();
    }
}
