package com.dcp.order.api;

import com.dcp.order.order.OrderService;
import com.dcp.order.order.OrderService.StoredResponse;
import com.dcp.order.reconcile.CaseRepository;
import com.dcp.order.reconcile.CaseRepository.CaseRecord;
import com.dcp.order.reconcile.CaseRepository.StoredAction;
import com.dcp.order.reconcile.ReconciliationService;
import com.dcp.order.reconcile.ReconciliationService.Result;
import com.dcp.web.error.ApiException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/**
 * Admin endpoints (PROJECT_SPEC.md §4.5, §6.8.5): refund succession, the reconciliation case list,
 * and operator actions. Every action needs an {@code Idempotency-Key} and a non-blank note; the
 * response is stored per (actor, key) so a repeated request replays it instead of acting twice.
 */
@RestController
@RequestMapping("/api/v1/admin")
public class AdminController {

    static final Set<String> ACTIONS = Set.of("RETRY", "RETRY_REFUND", "HANDOFF_TO_CANCELLATION",
            "QUARANTINE_SAGA", "ASSIGN_INTENT", "CLOSE");

    /** Matches the {@code note} columns (operator_action, saga_quarantine, reconciliation_case). */
    static final int MAX_NOTE = 1000;

    private final OrderService orders;
    private final CaseRepository cases;
    private final ReconciliationService reconciliation;
    private final JsonMapper json;
    private final TransactionTemplate transactions;

    public AdminController(OrderService orders, CaseRepository cases, ReconciliationService reconciliation,
                           JsonMapper json, TransactionTemplate transactions) {
        this.orders = orders;
        this.cases = cases;
        this.reconciliation = reconciliation;
        this.json = json;
        this.transactions = transactions;
    }

    /** 202 when a {@code REFUND} saga was started; 409 when the order is not refundable (F32). */
    @PostMapping("/orders/{id}/refund")
    public ResponseEntity<String> refund(@PathVariable UUID id,
                                         @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                         Authentication authentication) {
        StoredResponse response = orders.refund(id, caller(authentication), key);
        return ResponseEntity.status(response.status()).contentType(MediaType.APPLICATION_JSON)
                .header("Idempotent-Replayed", String.valueOf(response.replayed())).body(response.body());
    }

    public record CaseView(UUID id, UUID orderId, UUID sagaId, String reason, String status, int autoAttempts,
                           String resolution, Long fenceGeneration, String fenceInventoryStatus,
                           String fencePaymentStatus, String openedAt) {

        static CaseView of(CaseRecord c) {
            return new CaseView(c.id(), c.orderId(), c.sagaId(), c.reason(), c.status(), c.autoAttempts(),
                    c.resolution(), c.fenceGeneration(), c.fenceInventoryStatus(), c.fencePaymentStatus(),
                    c.openedAt() == null ? null : c.openedAt().toString());
        }
    }

    @GetMapping("/reconciliation-cases")
    public List<CaseView> list(@RequestParam(required = false) String status,
                               @RequestParam(required = false) Boolean requiresOperator,
                               @RequestParam(defaultValue = "50") int limit) {
        if (status != null && !Set.of("OPEN", "CLAIMED", "AWAITING_OPERATOR", "RESOLVED").contains(status)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-status", "Invalid status",
                    "status must be OPEN, CLAIMED, AWAITING_OPERATOR or RESOLVED.");
        }
        return cases.list(status, requiresOperator, Math.max(1, Math.min(limit, 200))).stream().map(CaseView::of)
                .toList();
    }

    public record ActionRequest(String action, String note) {
    }

    @PostMapping("/reconciliation-cases/{caseId}/actions")
    public ResponseEntity<String> act(@PathVariable UUID caseId,
                                      @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                      @RequestBody ActionRequest request, Authentication authentication) {
        UUID actor = caller(authentication);
        UUID idempotencyKey = parseKey(key);
        Optional<ResponseEntity<String>> replay = replay(actor, idempotencyKey, caseId, request);
        if (replay.isPresent()) {
            return replay.get();
        }
        if (request.action() == null || !ACTIONS.contains(request.action())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-action", "Invalid action",
                    "action must be one of " + ACTIONS + ".");
        }
        if (request.note() == null || request.note().isBlank() || request.note().strip().length() > MAX_NOTE) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "note-required", "Note required",
                    "Every operator action needs a note (at most " + MAX_NOTE + " characters).");
        }
        CaseRecord c = cases.find(caseId).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "not-found",
                "Case not found", "No such reconciliation case."));
        String actorName = "admin:" + actor;
        String note = request.note().strip();
        // The response is stored in the same transaction that applies the action (§6.8.5): an action
        // never takes effect without its audit and idempotency record. A lost claim changed nothing
        // and is not stored, so the operator may retry with the same key.
        ReconciliationService.Audit audit = result -> {
            if (!cases.storeAction(actor, idempotencyKey, caseId, request.action(), note, code(result),
                    body(caseId, request, result))) {
                throw new DuplicateAction();
            }
        };
        Result result;
        try {
            if ("RESOLVED".equals(c.status())) {
                Result resolved = Result.of("REJECTED", null, "The case is already resolved");
                transactions.executeWithoutResult(s -> audit.record(resolved));
                result = resolved;
            } else {
                result = switch (request.action()) {
                    case "RETRY" -> reconciliation.retry(c, actorName, audit);
                    case "RETRY_REFUND" -> reconciliation.retryRefund(c, actorName, note, audit);
                    case "HANDOFF_TO_CANCELLATION" -> reconciliation.handoffToCancellation(c, actorName, note, audit);
                    case "QUARANTINE_SAGA" -> reconciliation.quarantine(c, actorName, note, audit);
                    case "ASSIGN_INTENT" -> reconciliation.assignIntent(c, actorName, note, audit);
                    default -> reconciliation.close(c, actorName, note, audit);
                };
            }
        } catch (DuplicateAction raced) {
            // A concurrent request with the same key committed first; this one was rolled back.
            return replay(actor, idempotencyKey, caseId, request).orElseThrow();
        }
        return ResponseEntity.status(code(result)).contentType(MediaType.APPLICATION_JSON)
                .header("Idempotent-Replayed", "false").body(body(caseId, request, result));
    }

    /** Thrown inside the action's transaction to roll it back when the key was stored concurrently. */
    private static final class DuplicateAction extends RuntimeException {

        DuplicateAction() {
            super(null, null, false, false);
        }
    }

    private Optional<ResponseEntity<String>> replay(UUID actor, UUID key, UUID caseId, ActionRequest request) {
        Optional<StoredAction> stored = cases.storedAction(actor, key);
        if (stored.isEmpty()) {
            return Optional.empty();
        }
        if (!stored.get().caseId().equals(caseId) || !stored.get().action().equals(request.action())) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "idempotency-key-reused",
                    "Idempotency-Key reused", "This key was used for a different case or action.");
        }
        return Optional.of(ResponseEntity.status(stored.get().responseCode()).contentType(MediaType.APPLICATION_JSON)
                .header("Idempotent-Replayed", "true").body(stored.get().responseBody()));
    }

    private static int code(Result result) {
        return switch (result.outcome()) {
            case "REJECTED", "NOT_CLAIMED" -> 409;
            default -> 200;
        };
    }

    private String body(UUID caseId, ActionRequest request, Result result) {
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("caseId", caseId.toString());
        body.put("action", request.action());
        body.put("outcome", result.outcome());
        body.put("cell", result.cell());
        body.put("detail", result.detail());
        return json.writeValueAsString(body);
    }

    private static UUID parseKey(String key) {
        try {
            if (key != null) {
                return UUID.fromString(key);
            }
        } catch (IllegalArgumentException ignored) {
            // fall through
        }
        throw new ApiException(HttpStatus.BAD_REQUEST, "idempotency-key-required", "Idempotency-Key required",
                "Admin actions require an Idempotency-Key header holding a UUID.");
    }

    private static UUID caller(Authentication authentication) {
        return UUID.fromString(authentication.getName());
    }
}
