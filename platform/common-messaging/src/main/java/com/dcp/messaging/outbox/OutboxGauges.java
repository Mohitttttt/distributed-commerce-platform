package com.dcp.messaging.outbox;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Outbox backlog gauges (PROJECT_SPEC.md §10), read from {@code outbox_message} at scrape time, both
 * on the partial index of unpublished rows:
 *
 * <ul>
 *   <li>{@code outbox_pending_messages}: rows not yet published;</li>
 *   <li>{@code outbox_publish_lag_seconds}: age of the oldest unpublished row by database time, zero
 *       when none is pending. It grows while the broker or the relay is down, so it is the alerted
 *       signal (ADR-0010).</li>
 * </ul>
 *
 * A failed query yields {@code NaN} for that scrape rather than a stale value.
 */
public class OutboxGauges {

    private static final String PENDING = "SELECT count(*) FROM outbox_message WHERE published_at IS NULL";
    private static final String OLDEST = "SELECT EXTRACT(EPOCH FROM now() - created_at) FROM outbox_message "
            + "WHERE published_at IS NULL ORDER BY seq LIMIT 1";

    private final JdbcTemplate jdbc;

    public OutboxGauges(JdbcTemplate jdbc, MeterRegistry meters) {
        this.jdbc = jdbc;
        if (meters == null) {
            return;
        }
        Gauge.builder("outbox_pending_messages", this, OutboxGauges::pending)
                .description("Outbox rows not yet published").register(meters);
        Gauge.builder("outbox_publish_lag_seconds", this, OutboxGauges::lagSeconds)
                .description("Age of the oldest unpublished outbox row").baseUnit("seconds").register(meters);
    }

    double pending() {
        try {
            Long count = jdbc.queryForObject(PENDING, Long.class);
            return count == null ? 0 : count;
        } catch (RuntimeException e) {
            return Double.NaN;
        }
    }

    double lagSeconds() {
        try {
            List<Double> oldest = jdbc.queryForList(OLDEST, Double.class);
            return oldest.isEmpty() || oldest.get(0) == null ? 0 : Math.max(0, oldest.get(0));
        } catch (RuntimeException e) {
            return Double.NaN;
        }
    }
}
