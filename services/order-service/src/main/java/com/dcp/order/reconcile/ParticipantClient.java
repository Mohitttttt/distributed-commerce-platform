package com.dcp.order.reconcile;

import com.dcp.order.domain.ParticipantView;
import com.dcp.order.domain.Step;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;

/**
 * Reconciliation's observe step (PROJECT_SPEC.md §6.8.2 step 3): the participants' status queries,
 * with service tokens for each audience, called outside any transaction. A participant that cannot
 * answer within the status-query timeout is "unreachable" (C2). The same parser reads the snapshot
 * carried by an {@code OrderFenced} reply.
 */
public class ParticipantClient {

    private static final Logger log = LoggerFactory.getLogger(ParticipantClient.class);

    private final RestClient inventory;
    private final RestClient payment;

    public ParticipantClient(RestClient inventory, RestClient payment) {
        this.inventory = inventory;
        this.payment = payment;
    }

    /** A participant could not be queried (C2). */
    public static class ParticipantUnreachable extends RuntimeException {
        public ParticipantUnreachable(Step.Participant participant, Throwable cause) {
            super(participant + " unreachable", cause);
        }
    }

    /** Both views, and the raw snapshots they were parsed from (kept as the step's evidence). */
    public record Observation(ParticipantView inventory, ParticipantView payment, JsonNode inventoryRaw,
                              JsonNode paymentRaw) {

        public ParticipantView of(Step.Participant participant) {
            return participant == Step.Participant.INVENTORY ? inventory : payment;
        }

        public JsonNode rawOf(Step.Participant participant) {
            return participant == Step.Participant.INVENTORY ? inventoryRaw : paymentRaw;
        }
    }

    public Observation observe(UUID orderId) {
        JsonNode inventoryRaw = query(Step.Participant.INVENTORY, inventory, "/internal/v1/reservations", orderId);
        JsonNode paymentRaw = query(Step.Participant.PAYMENT, payment, "/internal/v1/payments", orderId);
        return new Observation(parse(Step.Participant.INVENTORY, inventoryRaw), parse(Step.Participant.PAYMENT,
                paymentRaw), inventoryRaw, paymentRaw);
    }

    private static JsonNode query(Step.Participant participant, RestClient client, String path, UUID orderId) {
        try {
            JsonNode body = client.get().uri(path + "?orderId={id}", orderId).retrieve().body(JsonNode.class);
            if (body == null || !body.isObject()) {
                throw new ParticipantUnreachable(participant, null);
            }
            return body;
        } catch (RestClientException e) {
            log.warn("{} status query for order {} failed: {}", participant, orderId, e.getClass().getSimpleName());
            throw new ParticipantUnreachable(participant, e);
        }
    }

    /** Parses a participant snapshot (status-query body or the {@code snapshot} of an {@code OrderFenced}). */
    public static ParticipantView parse(Step.Participant participant, JsonNode snapshot) {
        JsonNode aggregate = snapshot.path(participant == Step.Participant.INVENTORY ? "reservation" : "payment");
        boolean present = aggregate.isObject();
        List<ParticipantView.Line> lines = new ArrayList<>();
        if (present) {
            for (JsonNode line : aggregate.path("lines")) {
                lines.add(new ParticipantView.Line(line.path("sku").asString(), line.path("quantity").asInt()));
            }
        }
        List<ParticipantView.Receipt> receipts = new ArrayList<>();
        for (JsonNode r : snapshot.path("receipts")) {
            receipts.add(new ParticipantView.Receipt(uuid(r.path("receiptId")), r.path("sagaGeneration").asLong(),
                    uuid(r.path("sagaId")), text(r.path("step")), text(r.path("operationKey")),
                    text(r.path("commandType")), text(r.path("outcome")), text(r.path("reason")),
                    text(r.path("resultingState")), r.path("participantVersion").asLong()));
        }
        return new ParticipantView(participant, snapshot.path("acceptedGeneration").asLong(),
                uuid(snapshot.path("lastControlOperationId")), present ? text(aggregate.path("status")) : null,
                present ? aggregate.path("version").asLong() : null,
                present && aggregate.path("amount").isNumber() ? aggregate.path("amount").decimalValue() : null,
                present ? text(aggregate.path("currency")) : null, lines, receipts);
    }

    private static String text(JsonNode node) {
        return node.isString() ? node.asString() : null;
    }

    private static UUID uuid(JsonNode node) {
        return node.isString() ? UUID.fromString(node.asString()) : null;
    }
}
