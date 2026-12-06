package com.dcp.catalog;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** The catalog migration carries the reference outbox DDL from common-messaging verbatim (ADR-0005). */
class OutboxSchemaTest {

    @Test
    void migrationContainsTheReferenceOutboxTable() throws IOException {
        String reference = read("db/outbox/outbox_message.sql");
        String migration = read("db/migration/V1__catalog_schema.sql");
        assertThat(migration.replace("\r\n", "\n")).contains(reference.replace("\r\n", "\n").strip());
    }

    private static String read(String resource) throws IOException {
        try (InputStream in = OutboxSchemaTest.class.getClassLoader().getResourceAsStream(resource)) {
            assertThat(in).as(resource).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
