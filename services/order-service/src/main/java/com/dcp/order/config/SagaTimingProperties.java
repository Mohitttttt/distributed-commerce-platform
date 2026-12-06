package com.dcp.order.config;

import com.dcp.order.domain.SagaTimings;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * The timing properties of PROJECT_SPEC.md §6.7 under their specified names
 * ({@code dcp.saga.*}, {@code dcp.inventory.reservation.safety-margin}, {@code dcp.time.max-clock-skew},
 * {@code dcp.payment.authorization-ttl}, {@code dcp.reconciliation.claim-ttl}). {@link #timings()}
 * applies the startup rules, so an inconsistent configuration stops the service (R9).
 */
@Validated
@ConfigurationProperties("dcp")
public record SagaTimingProperties(@Valid @NotNull Saga saga, @Valid @NotNull Time time,
                                   @Valid @NotNull Payment payment, @Valid @NotNull Reconciliation reconciliation,
                                   @Valid @NotNull Inventory inventory) {

    public record Saga(@DefaultValue("30s") Duration stepTimeout, @DefaultValue("3") int maxStepAttempts,
                       @DefaultValue("5m") Duration preCommitDeadline,
                       @DefaultValue("30m") Duration outcomeResolutionWindow,
                       @DefaultValue("1h") Duration compensationRetryWindow,
                       @DefaultValue("60s") Duration commitLeaseMargin) {
    }

    public record Time(@DefaultValue("2s") Duration maxClockSkew) {
    }

    public record Payment(@DefaultValue("7d") Duration authorizationTtl) {
    }

    /**
     * @param maxAutoAttempts automatic attempts per case before {@code AUTO_RESOLUTION_EXHAUSTED} (F30)
     * @param backoff         first and maximum delay between automatic attempts (doubling)
     * @param maxCasesPerOrder loop protection: cases opened for one order within 24 h (F30)
     */
    public record Reconciliation(@DefaultValue("2m") Duration claimTtl,
                                 @DefaultValue("5s") Duration statusQueryTimeout,
                                 @DefaultValue("5") @Min(1) int maxAutoAttempts,
                                 @Valid @NotNull @DefaultValue Backoff backoff,
                                 @DefaultValue("3") @Min(1) int maxCasesPerOrder) {
    }

    public record Backoff(@DefaultValue("1m") Duration initial, @DefaultValue("30m") Duration max) {
    }

    public record Inventory(@Valid @NotNull Reservation reservation) {
    }

    public record Reservation(@DefaultValue("5m") Duration safetyMargin) {
    }

    public SagaTimings timings() {
        return new SagaTimings(saga.stepTimeout(), saga.maxStepAttempts(), saga.preCommitDeadline(),
                saga.outcomeResolutionWindow(), saga.compensationRetryWindow(), inventory.reservation().safetyMargin(),
                saga.commitLeaseMargin(), time.maxClockSkew(), payment.authorizationTtl(),
                reconciliation.claimTtl(), reconciliation.statusQueryTimeout());
    }
}
