package com.dcp.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dcp.events.catalog.ProductEventPayload;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

class MessageEnvelopeTest {

    private static final UUID ID = UUID.fromString("0193a1b2-7c4d-7e8f-9a0b-1c2d3e4f5a6b");

    @Test
    void roundTripsThroughJsonWithTheSpecifiedFieldNames() {
        ProductEventPayload payload = new ProductEventPayload(ID, "SKU-1", "Mug", new BigDecimal("12.50"), "EUR",
                "ACTIVE", null, 3, Instant.parse("2026-01-01T00:00:00Z"));
        MessageEnvelope<ProductEventPayload> envelope = new MessageEnvelope<>(ID, "ProductCreated", 1,
                Instant.parse("2026-01-01T00:00:00Z"), "catalog-service", ID, null, "Product", ID.toString(),
                null, payload);

        JsonMapper json = JsonMapper.builder().findAndAddModules().build();
        String text = json.writeValueAsString(envelope);
        MessageEnvelope<ProductEventPayload> read = json.readValue(text, new TypeReference<>() { });

        assertThat(text).contains("\"messageId\"", "\"messageType\":\"ProductCreated\"", "\"schemaVersion\":1",
                "\"occurredAt\"", "\"producer\"", "\"correlationId\"", "\"causationId\"", "\"aggregateType\"",
                "\"aggregateId\"", "\"traceparent\"", "\"payload\"");
        assertThat(read).isEqualTo(envelope);
    }

    @Test
    void rejectsIncompleteEnvelopes() {
        assertThatThrownBy(() -> new MessageEnvelope<>(ID, " ", 1, Instant.EPOCH, "p", ID, null, "A", "1", null, "x"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MessageEnvelope<>(ID, "T", 0, Instant.EPOCH, "p", ID, null, "A", "1", null, "x"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MessageEnvelope<>(ID, "T", 1, Instant.EPOCH, "p", ID, null, "A", "1", null, null))
                .isInstanceOf(NullPointerException.class);
    }
}
