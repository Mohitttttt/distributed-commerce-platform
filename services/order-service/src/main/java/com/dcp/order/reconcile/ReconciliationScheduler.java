package com.dcp.order.reconcile;

import com.dcp.order.config.ReconciliationProperties;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * Runs the reconciliation job (due {@code OPEN} cases and expired claims, §6.8.2), re-issues
 * unacknowledged fence-only CLOSE fences (F38), and runs the invariant sweep (§6.8.6). Every item is
 * its own claim and transaction, so several instances can run this safely (F26).
 */
@Component
public class ReconciliationScheduler implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationScheduler.class);

    private final ReconciliationService reconciliation;
    private final InvariantSweep sweep;
    private final ReconciliationProperties properties;
    private ScheduledExecutorService executor;

    public ReconciliationScheduler(ReconciliationService reconciliation, InvariantSweep sweep,
                                   ReconciliationProperties properties) {
        this.reconciliation = reconciliation;
        this.sweep = sweep;
        this.properties = properties;
    }

    /** One job pass; tests call it directly. */
    public int runOnce() {
        int batch = properties.job().batchSize();
        return reconciliation.reissueCloseFences(batch) + reconciliation.runDue(batch);
    }

    public int sweepOnce() {
        return sweep.runOnce(properties.sweep().batchSize(), properties.sweep().recheckAfter());
    }

    @Override
    public synchronized void start() {
        if (!properties.job().enabled() && !properties.sweep().enabled()) {
            return;
        }
        executor = Executors.newScheduledThreadPool(1, runnable -> {
            Thread thread = new Thread(runnable, "reconciliation");
            thread.setDaemon(true);
            return thread;
        });
        if (properties.job().enabled()) {
            long interval = properties.job().interval().toMillis();
            executor.scheduleWithFixedDelay(() -> guarded("job", this::runOnce), interval, interval,
                    TimeUnit.MILLISECONDS);
        }
        if (properties.sweep().enabled()) {
            long interval = properties.sweep().interval().toMillis();
            executor.scheduleWithFixedDelay(() -> guarded("sweep", this::sweepOnce), interval, interval,
                    TimeUnit.MILLISECONDS);
        }
    }

    private static void guarded(String what, java.util.function.IntSupplier pass) {
        try {
            pass.getAsInt();
        } catch (RuntimeException e) {
            log.warn("Reconciliation {} pass failed: {}", what, e.toString());
        }
    }

    @Override
    public synchronized void stop() {
        if (executor != null) {
            executor.shutdown();
            try {
                if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
                    executor.shutdownNow();
                }
            } catch (InterruptedException e) {
                executor.shutdownNow();
                Thread.currentThread().interrupt();
            }
            executor = null;
        }
    }

    @Override
    public synchronized boolean isRunning() {
        return executor != null;
    }
}
