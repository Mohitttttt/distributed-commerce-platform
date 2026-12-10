package com.dcp.order.reconcile;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Reconciliation gauges (PROJECT_SPEC.md §10), read from {@code reconciliation_case} at scrape time:
 *
 * <ul>
 *   <li>{@code reconciliation_cases_unresolved{status}}: cases {@code OPEN}, {@code CLAIMED} or
 *       {@code AWAITING_OPERATOR}; alerted, critical when awaiting an operator;</li>
 *   <li>{@code participant_generation_mismatches}: unresolved {@code INTENT_CONFLICT} cases. A
 *       participant reporting a generation other than the saga's opens exactly this case and is never
 *       guessed through (AGENTS.md rule 7), so the gauge is the number of such mismatches awaiting
 *       resolution.</li>
 * </ul>
 *
 * A failed query yields {@code NaN} for that scrape rather than a stale value.
 */
@Component
public class ReconciliationGauges {

    static final List<String> UNRESOLVED = List.of("OPEN", "CLAIMED", "AWAITING_OPERATOR");

    private final JdbcTemplate jdbc;

    public ReconciliationGauges(JdbcTemplate jdbc, MeterRegistry meters) {
        this.jdbc = jdbc;
        for (String status : UNRESOLVED) {
            Gauge.builder("reconciliation_cases_unresolved", this, g -> g.unresolved(status))
                    .description("Reconciliation cases not yet resolved, by status").tag("status", status)
                    .register(meters);
        }
        Gauge.builder("participant_generation_mismatches", this, ReconciliationGauges::generationMismatches)
                .description("Unresolved INTENT_CONFLICT cases: a participant reported an unexpected generation")
                .register(meters);
    }

    double unresolved(String status) {
        return count("SELECT count(*) FROM reconciliation_case WHERE status = ?", status);
    }

    double generationMismatches() {
        return count("SELECT count(*) FROM reconciliation_case WHERE status <> 'RESOLVED' AND reason = ?",
                "INTENT_CONFLICT");
    }

    private double count(String sql, String argument) {
        try {
            Long count = jdbc.queryForObject(sql, Long.class, argument);
            return count == null ? 0 : count;
        } catch (RuntimeException e) {
            return Double.NaN;
        }
    }
}
