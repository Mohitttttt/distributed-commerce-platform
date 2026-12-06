package com.dcp.messaging.outbox;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * Runs the relay on one background thread: drains the outbox (cycles until a cycle claims less
 * than a full batch), then waits {@code poll-interval}; purges published rows every
 * {@code purge-interval}. Errors (database or broker down) are logged and retried next cycle.
 */
public class OutboxRelayScheduler implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelayScheduler.class);

    private final OutboxRelay relay;
    private final OutboxProperties properties;
    private ScheduledExecutorService executor;

    public OutboxRelayScheduler(OutboxRelay relay, OutboxProperties properties) {
        this.relay = relay;
        this.properties = properties;
    }

    @Override
    public synchronized void start() {
        executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "outbox-relay");
            thread.setDaemon(true);
            return thread;
        });
        executor.scheduleWithFixedDelay(this::drain, properties.pollInterval().toMillis(),
                properties.pollInterval().toMillis(), TimeUnit.MILLISECONDS);
        executor.scheduleWithFixedDelay(this::purge, properties.purgeInterval().toMillis(),
                properties.purgeInterval().toMillis(), TimeUnit.MILLISECONDS);
    }

    @Override
    public synchronized void stop() {
        if (executor != null) {
            executor.shutdown();
            try {
                if (!executor.awaitTermination(properties.confirmTimeout().toMillis() + 1000, TimeUnit.MILLISECONDS)) {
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

    /** Stops before the connection factory and the data source. */
    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 1000;
    }

    private void drain() {
        try {
            while (relay.relayOnce() >= properties.batchSize() && !Thread.currentThread().isInterrupted()) {
                // keep draining
            }
        } catch (RuntimeException e) {
            log.warn("Outbox relay cycle failed: {}", e.toString());
        }
    }

    private void purge() {
        try {
            int purged = relay.purgePublished();
            if (purged > 0) {
                log.info("Purged {} published outbox rows past retention", purged);
            }
        } catch (RuntimeException e) {
            log.warn("Outbox purge failed: {}", e.toString());
        }
    }
}
