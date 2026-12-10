package com.dcp.messaging.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.dcp.test.SharedContainers;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** {@code outbox_pending_messages} and {@code outbox_publish_lag_seconds} (PROJECT_SPEC.md §10). */
class OutboxGaugesIT {

    private static final String SCHEMA = "outbox_gauges_it";

    private static HikariDataSource dataSource;
    private static JdbcTemplate jdbc;

    @BeforeAll
    static void schema() throws Exception {
        PostgreSQLContainer postgres = SharedContainers.postgres();
        dataSource = new HikariDataSource();
        dataSource.setJdbcUrl(postgres.getJdbcUrl());
        dataSource.setUsername(postgres.getUsername());
        dataSource.setPassword(postgres.getPassword());
        dataSource.setMaximumPoolSize(2);
        new JdbcTemplate(dataSource).execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE; CREATE SCHEMA " + SCHEMA);
        dataSource.close();
        dataSource = new HikariDataSource();
        dataSource.setJdbcUrl(postgres.getJdbcUrl() + "&currentSchema=" + SCHEMA);
        dataSource.setUsername(postgres.getUsername());
        dataSource.setPassword(postgres.getPassword());
        dataSource.setMaximumPoolSize(2);
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute(Files.readString(Path.of("src/main/resources/db/outbox/outbox_message.sql")));
    }

    @AfterAll
    static void close() {
        dataSource.close();
    }

    @Test
    void theGaugesReportTheUnpublishedBacklogAndTheAgeOfItsOldestRow() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        new OutboxGauges(jdbc, meters);
        assertThat(gauge(meters, "outbox_pending_messages")).isZero();
        assertThat(gauge(meters, "outbox_publish_lag_seconds")).as("no backlog, no lag").isZero();

        insert("now() - interval '90 seconds'", false);
        insert("now() - interval '10 seconds'", false);
        insert("now() - interval '1 hour'", true);

        assertThat(gauge(meters, "outbox_pending_messages")).isEqualTo(2.0);
        assertThat(gauge(meters, "outbox_publish_lag_seconds"))
                .as("the oldest unpublished row; published rows do not count").isBetween(90.0, 120.0);

        jdbc.execute("DROP TABLE outbox_message");
        assertThat(gauge(meters, "outbox_pending_messages")).as("a failed query is not a stale value").isNaN();
        assertThat(gauge(meters, "outbox_publish_lag_seconds")).isNaN();
    }

    private static void insert(String createdAt, boolean published) {
        jdbc.update("INSERT INTO outbox_message (id, aggregate_type, aggregate_id, message_type, exchange, routing_key, "
                + "payload, created_at, published_at) VALUES (?, 'Product', 'p', 'ProductCreated', 'commerce.events', "
                + "'catalog.product-created', '{}'::jsonb, " + createdAt + ", " + (published ? "now()" : "NULL") + ")",
                UUID.randomUUID());
    }

    private static double gauge(SimpleMeterRegistry meters, String name) {
        return meters.get(name).gauge().value();
    }
}
