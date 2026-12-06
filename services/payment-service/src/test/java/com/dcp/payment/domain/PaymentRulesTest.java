package com.dcp.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.EnumSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** §5.3 payment state machine, exhaustively, and the deterministic simulation rules (§4.6). */
class PaymentRulesTest {

    private static final Set<String> LEGAL = Set.of("AUTHORIZED>CAPTURED", "AUTHORIZED>VOIDED", "AUTHORIZED>EXPIRED",
            "CAPTURED>REFUND_PENDING", "REFUND_PENDING>REFUNDED", "REFUND_PENDING>REFUND_FAILED",
            "REFUND_FAILED>REFUND_PENDING");

    @Test
    void exactlyTheDiagramsTransitionsAreLegal() {
        for (PaymentStatus from : PaymentStatus.values()) {
            for (PaymentStatus to : PaymentStatus.values()) {
                if (LEGAL.contains(from + ">" + to)) {
                    assertThat(from.transitionTo(to)).isEqualTo(to);
                } else {
                    assertThatThrownBy(() -> from.transitionTo(to)).as("%s -> %s", from, to)
                            .isInstanceOf(IllegalStateException.class);
                }
            }
        }
    }

    @Test
    void finalStatesAndFundGroups() {
        assertThat(EnumSet.allOf(PaymentStatus.class).stream().filter(PaymentStatus::isFinal))
                .containsExactlyInAnyOrder(PaymentStatus.DECLINED, PaymentStatus.VOIDED, PaymentStatus.EXPIRED,
                        PaymentStatus.REFUNDED);
        assertThat(PaymentStatus.NO_FUNDS).containsExactlyInAnyOrder(PaymentStatus.DECLINED, PaymentStatus.VOIDED,
                PaymentStatus.EXPIRED);
        assertThat(PaymentStatus.FUNDS_TAKEN).containsExactlyInAnyOrder(PaymentStatus.CAPTURED,
                PaymentStatus.REFUND_PENDING, PaymentStatus.REFUND_FAILED);
    }

    private static final SimulationRules RULES = new SimulationRules(new BigDecimal("1000.00"),
            Set.of(new BigDecimal("666.66")), Set.of(new BigDecimal("777.77")), Set.of(new BigDecimal("888.88")));

    @Test
    void amountsAboveTheLimitAreDeclinedAtTheBoundary() {
        assertThat(RULES.authorizationDecline(new BigDecimal("1000.00"))).isEmpty();
        assertThat(RULES.authorizationDecline(new BigDecimal("1000.01"))).contains(SimulationRules.LIMIT_EXCEEDED);
    }

    @Test
    void magicAmountsTriggerTheirFailureRegardlessOfScale() {
        assertThat(RULES.authorizationDecline(new BigDecimal("666.660"))).contains(SimulationRules.INSUFFICIENT_FUNDS);
        assertThat(RULES.captureFailure(new BigDecimal("777.77"))).contains(SimulationRules.CAPTURE_DECLINED);
        assertThat(RULES.refundFailure(new BigDecimal("888.88"))).contains(SimulationRules.REFUND_DECLINED);
        assertThat(RULES.captureFailure(new BigDecimal("666.66"))).isEmpty();
        assertThat(RULES.refundFailure(new BigDecimal("10.00"))).isEmpty();
    }

    @Test
    void aNonPositiveLimitIsRejectedAtStartup() {
        assertThatThrownBy(() -> new SimulationRules(BigDecimal.ZERO, null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
