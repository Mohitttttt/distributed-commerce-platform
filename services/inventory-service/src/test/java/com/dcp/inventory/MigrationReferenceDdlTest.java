package com.dcp.inventory;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** The migration carries the common-messaging reference DDL verbatim (ADR-0005, §8.2). */
class MigrationReferenceDdlTest {

    @Test
    void migrationContainsTheReferenceOutboxAndInboxTables() throws IOException {
        String migration = read("db/migration/V1__inventory_schema.sql").replace("\r\n", "\n");
        assertThat(migration).contains(read("db/outbox/outbox_message.sql").replace("\r\n", "\n").strip());
        assertThat(migration).contains(read("db/inbox/processed_message.sql").replace("\r\n", "\n").strip());
    }

    private static String read(String resource) throws IOException {
        try (InputStream in = MigrationReferenceDdlTest.class.getClassLoader().getResourceAsStream(resource)) {
            assertThat(in).as(resource).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
