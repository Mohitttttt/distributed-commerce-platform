package com.dcp.order.saga;

import com.dcp.order.config.OrderProperties;
import com.dcp.order.order.OrderService;
import com.dcp.order.saga.SagaRepository.DueStep;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Evaluates saga deadlines in database time (PROJECT_SPEC.md §6.7, F4, F5, F9, F11, F14, F19): due
 * steps are re-issued or acted on, and placements past the pre-commit deadline are handed off. Each
 * item is one transaction that re-checks everything under the order-row lock, so a reply or an API
 * call racing the scheduler is serialized with it (F31). Restart recovery is the same pass: every
 * deadline is persisted.
 */
@Component
public class SagaScheduler implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(SagaScheduler.class);

    private final SagaRepository repository;
    private final SagaEngine engine;
    private final OrderService orders;
    private final TransactionTemplate transactions;
    private final OrderProperties properties;
    private ScheduledExecutorService executor;

    public SagaScheduler(SagaRepository repository, SagaEngine engine, OrderService orders,
                         TransactionTemplate transactions, OrderProperties properties) {
        this.repository = repository;
        this.engine = engine;
        this.orders = orders;
        this.transactions = transactions;
        this.properties = properties;
    }

    /** One pass; returns the number of items examined. Tests call it directly. */
    public int runOnce() {
        int batch = properties.scheduler().batchSize();
        int handled = 0;
        for (UUID orderId : repository.placementsPastPreCommitDeadline(batch)) {
            handled += run(() -> engine.preCommitDeadline(orderId), orderId);
        }
        for (DueStep due : repository.dueSteps(batch)) {
            handled += run(() -> engine.stepDeadline(due.orderId(), due.sagaId(), due.step()), due.orderId());
        }
        return handled;
    }

    private int run(Runnable work, UUID orderId) {
        try {
            transactions.executeWithoutResult(status -> work.run());
            return 1;
        } catch (RuntimeException e) {
            // Another transaction changed the order first (or a transient failure): next pass re-checks.
            log.warn("Saga deadline for order {} not applied: {}", orderId, e.toString());
            return 0;
        }
    }

    @Override
    public synchronized void start() {
        if (!properties.scheduler().enabled()) {
            return;
        }
        executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "saga-scheduler");
            thread.setDaemon(true);
            return thread;
        });
        long interval = properties.scheduler().interval().toMillis();
        executor.scheduleWithFixedDelay(this::tick, interval, interval, TimeUnit.MILLISECONDS);
    }

    private void tick() {
        try {
            runOnce();
            orders.purgeExpiredIdempotencyRecords();
        } catch (RuntimeException e) {
            log.warn("Saga scheduler pass failed: {}", e.toString());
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
