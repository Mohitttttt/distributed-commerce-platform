package com.dcp.order.reconcile;

import com.dcp.events.MessageEnvelope;
import com.dcp.order.reconcile.CaseRepository.CaseRecord;
import com.dcp.order.saga.SagaRepository;
import com.dcp.web.id.UuidV7;
import java.time.Clock;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/**
 * Fence replies for a fence-only {@code CLOSE} (PROJECT_SPEC.md §6.2.6): {@code OrderFenced} with
 * {@code sagaId = null} and the case as control operation. Runs in the consumer's transaction,
 * order row first. The case becomes due for verification only once both acknowledgements are
 * durable (R12, F38); a rejection or another generation is {@code INTENT_CONFLICT} (F39).
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
public class CaseFenceHandler {

    private final SagaRepository sagas;
    private final CaseRepository cases;
    private final JsonMapper json;
    private final Clock clock;

    public CaseFenceHandler(SagaRepository sagas, CaseRepository cases, JsonMapper json, Clock clock) {
        this.sagas = sagas;
        this.cases = cases;
        this.json = json;
        this.clock = clock;
    }

    public void fenced(MessageEnvelope<?> envelope, String participant, UUID orderId, UUID caseId,
                       UUID controlOperationId, long acceptedGeneration) {
        Optional<CaseRecord> c = lockedCase(orderId, caseId);
        if (c.isEmpty() || !caseId.equals(controlOperationId)) {
            observe(envelope, orderId, caseId);
            return;
        }
        if (c.get().fenceGeneration() == null || acceptedGeneration != c.get().fenceGeneration()) {
            rejected(envelope, participant, orderId, caseId, "GENERATION_MISMATCH");
            return;
        }
        CaseRecord updated = cases.markFence(caseId, participant, "ACKNOWLEDGED");
        event(caseId, "CLOSE_FENCE_ACKNOWLEDGED", Map.of("participant", participant, "generation", acceptedGeneration));
        if (updated.bothFenced()) {
            cases.closeFenced(caseId);
        }
    }

    public void rejected(MessageEnvelope<?> envelope, String participant, UUID orderId, UUID caseId, String reason) {
        Optional<CaseRecord> c = lockedCase(orderId, caseId);
        if (c.isEmpty()) {
            observe(envelope, orderId, caseId);
            return;
        }
        cases.markFence(caseId, participant, "REJECTED");
        sagas.markCaseConflict(caseId);
        event(caseId, "CLOSE_FENCE_REJECTED", Map.of("participant", participant, "reason", reason));
    }

    private Optional<CaseRecord> lockedCase(UUID orderId, UUID caseId) {
        if (sagas.lockOrder(orderId).isEmpty()) {
            return Optional.empty();
        }
        return cases.lock(caseId).filter(c -> c.orderId().equals(orderId) && c.closing()
                && !"RESOLVED".equals(c.status()));
    }

    private void observe(MessageEnvelope<?> envelope, UUID orderId, UUID caseId) {
        sagas.insertObservation(UuidV7.generate(clock), orderId, envelope.messageId(), envelope.messageType(), null,
                null, null, "INFORMATIONAL", json.writeValueAsString(envelope.payload()));
    }

    private void event(UUID caseId, String event, Map<String, ?> detail) {
        sagas.insertCaseEvent(UuidV7.generate(clock), caseId, event, "order-service", json.writeValueAsString(detail));
    }
}
