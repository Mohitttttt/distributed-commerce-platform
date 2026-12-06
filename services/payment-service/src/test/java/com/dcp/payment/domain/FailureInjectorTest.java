package com.dcp.payment.domain;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dcp.payment.command.FailureInjector;
import com.dcp.payment.config.PaymentProperties;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Transient-failure injection (§4.6): seeded and deterministic, never a permanent failure. */
class FailureInjectorTest {

    private static FailureInjector injector(double rate) {
        return new FailureInjector(new PaymentProperties(Duration.ofDays(7), 50, new PaymentProperties.Simulation(
                new BigDecimal("1000"), Set.of(), Set.of(), Set.of(), Duration.ZERO, Duration.ZERO, rate, 7),
                new PaymentProperties.Scheduler(false, Duration.ofSeconds(1), 10)));
    }

    @Test
    void rateZeroNeverFailsAndRateOneAlwaysFails() {
        FailureInjector never = injector(0.0);
        FailureInjector always = injector(1.0);
        for (int i = 0; i < 100; i++) {
            assertThatCode(() -> never.beforeEffect("CapturePayment")).doesNotThrowAnyException();
            assertThatThrownBy(() -> always.beforeEffect("CapturePayment"))
                    .isInstanceOf(FailureInjector.SimulatedTransientFailure.class);
        }
    }

    @Test
    void theSameSeedFailsOnTheSameCalls() {
        FailureInjector a = injector(0.5);
        FailureInjector b = injector(0.5);
        for (int i = 0; i < 200; i++) {
            boolean failedA = fails(a);
            boolean failedB = fails(b);
            org.assertj.core.api.Assertions.assertThat(failedA).isEqualTo(failedB);
        }
    }

    private static boolean fails(FailureInjector injector) {
        try {
            injector.beforeEffect("AuthorizePayment");
            return false;
        } catch (FailureInjector.SimulatedTransientFailure e) {
            return true;
        }
    }
}
