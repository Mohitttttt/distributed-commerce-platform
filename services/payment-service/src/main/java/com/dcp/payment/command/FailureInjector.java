package com.dcp.payment.command;

import com.dcp.payment.config.PaymentProperties;
import java.util.Random;
import org.springframework.stereotype.Component;

/**
 * Artificial latency and transient-failure injection (PROJECT_SPEC.md §4.6). A failure is thrown
 * before the effect, inside the consumer's transaction, so it rolls back and the broker redelivers
 * the command. Seeded, so a test run is deterministic.
 */
@Component
public class FailureInjector {

    private final long latencyMillis;
    private final double rate;
    private final Random random;

    public FailureInjector(PaymentProperties properties) {
        this.latencyMillis = properties.simulation().latency().toMillis();
        this.rate = properties.simulation().transientFailureRate();
        this.random = new Random(properties.simulation().seed());
    }

    public void beforeEffect(String commandType) {
        if (latencyMillis > 0) {
            try {
                Thread.sleep(latencyMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted during simulated latency", e);
            }
        }
        boolean fail;
        synchronized (random) {
            fail = rate > 0 && random.nextDouble() < rate;
        }
        if (fail) {
            throw new SimulatedTransientFailure(commandType);
        }
    }

    /** A transient failure: not a {@code PermanentMessageException}, so the delivery is retried. */
    public static final class SimulatedTransientFailure extends RuntimeException {

        SimulatedTransientFailure(String commandType) {
            super("Simulated transient failure before " + commandType);
        }
    }
}
