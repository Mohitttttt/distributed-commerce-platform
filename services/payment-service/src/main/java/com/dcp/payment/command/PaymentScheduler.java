package com.dcp.payment.command;

import com.dcp.payment.config.PaymentProperties;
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
 * Completes due refund attempts and expires authorizations past their window (PROJECT_SPEC.md §4.6,
 * §5.3), in database time. Each refund is its own transaction (fence, payment, attempt locked in
 * that order); expiry takes {@code SKIP LOCKED} batches. Errors are logged and retried next pass.
 */
@Component
public class PaymentScheduler implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(PaymentScheduler.class);

    private final PaymentRepository repository;
    private final PaymentCommandService commands;
    private final TransactionTemplate transactions;
    private final PaymentProperties properties;
    private ScheduledExecutorService executor;

    public PaymentScheduler(PaymentRepository repository, PaymentCommandService commands,
                            TransactionTemplate transactions, PaymentProperties properties) {
        this.repository = repository;
        this.commands = commands;
        this.transactions = transactions;
        this.properties = properties;
    }

    /** One pass; returns the number of refunds settled plus authorizations expired. Tests call it. */
    public int runOnce() {
        int done = 0;
        for (UUID attemptId : repository.dueAttempts(properties.scheduler().batchSize())) {
            try {
                transactions.executeWithoutResult(status -> commands.completeRefund(attemptId));
                done++;
            } catch (RuntimeException e) {
                log.warn("Refund attempt {} not completed: {}", attemptId, e.toString());
            }
        }
        Integer expired = transactions.execute(status -> {
            var due = repository.lockExpiredAuthorizations(properties.scheduler().batchSize());
            due.forEach(commands::expireAuthorization);
            return due.size();
        });
        return done + (expired == null ? 0 : expired);
    }

    @Override
    public synchronized void start() {
        if (!properties.scheduler().enabled()) {
            return;
        }
        executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "payment-scheduler");
            thread.setDaemon(true);
            return thread;
        });
        long interval = properties.scheduler().interval().toMillis();
        executor.scheduleWithFixedDelay(this::tick, interval, interval, TimeUnit.MILLISECONDS);
    }

    private void tick() {
        try {
            runOnce();
        } catch (RuntimeException e) {
            log.warn("Payment scheduler pass failed: {}", e.toString());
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
