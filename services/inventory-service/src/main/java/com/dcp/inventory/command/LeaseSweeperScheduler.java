package com.dcp.inventory.command;

import com.dcp.inventory.config.InventoryProperties;
import com.dcp.inventory.stock.StockService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * Runs the sweeper every {@code dcp.inventory.sweeper.interval} when enabled, and purges expired
 * idempotency records. Errors are logged and retried next cycle.
 */
@Component
public class LeaseSweeperScheduler implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(LeaseSweeperScheduler.class);

    private final LeaseSweeper sweeper;
    private final StockService stock;
    private final InventoryProperties properties;
    private ScheduledExecutorService executor;

    public LeaseSweeperScheduler(LeaseSweeper sweeper, StockService stock, InventoryProperties properties) {
        this.sweeper = sweeper;
        this.stock = stock;
        this.properties = properties;
    }

    @Override
    public synchronized void start() {
        if (!properties.sweeper().enabled()) {
            return;
        }
        executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "lease-sweeper");
            thread.setDaemon(true);
            return thread;
        });
        long interval = properties.sweeper().interval().toMillis();
        executor.scheduleWithFixedDelay(this::run, interval, interval, TimeUnit.MILLISECONDS);
    }

    private void run() {
        try {
            int expired = sweeper.sweep();
            if (expired > 0) {
                log.warn("Expired {} reservation(s) whose lease had passed", expired);
            }
            stock.purgeExpiredIdempotencyRecords();
        } catch (RuntimeException e) {
            log.warn("Lease sweep failed: {}", e.toString());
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
