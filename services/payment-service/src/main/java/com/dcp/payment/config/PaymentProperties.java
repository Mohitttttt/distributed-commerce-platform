package com.dcp.payment.config;

import com.dcp.payment.domain.SimulationRules;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Payment settings ({@code dcp.payment.*}), validated at startup.
 *
 * @param authorizationTtl how long an authorization stays capturable (§4.6, default 7 days)
 * @param receiptHistory   receipts included in snapshots and status queries (§6.8.3.1)
 * @param simulation       the deterministic simulation rules
 * @param scheduler        the refund completer and authorization-expiry sweeper
 */
@Validated
@ConfigurationProperties("dcp.payment")
public record PaymentProperties(@NotNull Duration authorizationTtl, @Min(1) @Max(500) int receiptHistory,
                                @Valid @NotNull Simulation simulation, @Valid @NotNull Scheduler scheduler) {

    /**
     * @param limit                 authorizations above this amount are declined (LIMIT_EXCEEDED)
     * @param declineAmounts        amounts declined with INSUFFICIENT_FUNDS
     * @param captureFailAmounts    amounts whose capture fails permanently
     * @param refundFailAmounts     amounts whose refund fails permanently
     * @param latency               artificial delay before every command's effect
     * @param refundDelay           how long a refund stays REFUND_PENDING before it completes
     * @param transientFailureRate  probability that a command fails before commit (redelivered)
     * @param seed                  seed of the failure injection, so tests are deterministic
     */
    public record Simulation(@NotNull @DecimalMin("0.01") BigDecimal limit, Set<BigDecimal> declineAmounts,
                             Set<BigDecimal> captureFailAmounts, Set<BigDecimal> refundFailAmounts,
                             @NotNull Duration latency, @NotNull Duration refundDelay,
                             @DecimalMin("0.0") @DecimalMax("1.0") double transientFailureRate, long seed) {

        public SimulationRules rules() {
            return new SimulationRules(limit, declineAmounts, captureFailAmounts, refundFailAmounts);
        }
    }

    /**
     * @param enabled   run the refund completer and authorization sweeper in this instance
     * @param interval  delay between passes
     * @param batchSize items handled per pass
     */
    public record Scheduler(boolean enabled, @NotNull Duration interval, @Min(1) @Max(1000) int batchSize) {
    }
}
