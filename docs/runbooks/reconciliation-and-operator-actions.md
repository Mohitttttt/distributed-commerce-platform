# Runbook: reconciliation cases and operator actions

**Alerts:** `ReconciliationCaseUnresolved` (warning: a case `OPEN`/`CLAIMED` for 5 minutes),
`ReconciliationCaseAwaitingOperator` (critical: any case `AWAITING_OPERATOR`),
`PaymentOrderMismatch` and `ParticipantGenerationMismatch` (critical).
**Dashboard:** Grafana → *Order saga funnel & reconciliation*.
**Spec:** PROJECT_SPEC.md §6.8 (reconciliation), §6.8.5 (operator actions), §6.8.8 (quarantine),
F9, F11, F15, F23–F30, F33, F34, F38, F39; ADR-0008.

## Background

A case is opened when a saga cannot decide on its own: an unresolved outcome, an exhausted retry
window, a refund failure, unavailable or conflicting intent, or an invariant violation. Opening a
case **suspends the saga and keeps the order's state**. The reconciliation job (every 5 s) claims
`OPEN` cases with a lease. It validates the saga's intent, queries both participants, and applies
one decision-matrix cell in a single transaction with version checks. After 5 automatic attempts
(backoff 1 m doubling to 30 m), or the third case for one order within 24 h, the case moves to
`AWAITING_OPERATOR`.

Invariants an operator must never break:
- A `CANCELLATION` or `REFUND` saga never yields `CONFIRMED`, and `CONFIRMED` is never inferred.
- Every ownership change and every compensation follows a two-participant generation fence. The
  API enforces this; never edit `saga_instance`, `orders` or participant tables by hand.

## 1. Find the case

All operator endpoints need an ADMIN token and go through the gateway.

```bash
TOKEN=...   # admin access token: POST /api/v1/auth/login
curl -s -H "Authorization: Bearer $TOKEN" \
  "http://localhost:8080/api/v1/admin/reconciliation-cases?status=AWAITING_OPERATOR&limit=50"
```

Each entry shows `orderId`, `sagaId`, `reason`, `status`, `autoAttempts`, the fence generation and
both participants' fence status. For context, read the order (`GET /api/v1/orders/{id}` as admin),
the participants (`GET /api/v1/payments?orderId=`, inventory reservation admin endpoints), and the
order's trace in Jaeger (search `order-service` by the `orderId` tag or the order's correlation id).

## 2. Choose the action by reason

| Reason | Meaning | Usual action |
|---|---|---|
| `OUTCOME_UNRESOLVED` | A commit or capture outcome stayed unknown through the resolution window (F9, F11) | Restore the participant, then `RETRY`. The job re-queries and applies the real outcome |
| `RETRY_WINDOW_EXHAUSTED` | A compensation or refund was not acknowledged within `compensation-retry-window` (F23, F24) | Fix the participant (often a parked message: [DLQ runbook](dlq-replay.md)), then `RETRY` |
| `REFUND_FAILED` | The payment provider refused a refund (F15) | Fix the cause at the provider, then `RETRY_REFUND` (a new `refundAttemptId`) |
| `AUTO_RESOLUTION_EXHAUSTED` | Automatic attempts or the per-order case budget ran out (F30) | Investigate as for the underlying reason; `RETRY` once the cause is gone |
| `INTENT_UNAVAILABLE` | The saga's intent failed validation or could not be read (F28, F34) | `QUARANTINE_SAGA`, then `ASSIGN_INTENT` or `CLOSE` (section 4) |
| `INTENT_CONFLICT` | Participant state contradicts a recorded step, a participant reported an unexpected generation, or CLOSE could not prove the invariant (F33, F39) | Investigate the participants first; see the [generation-fence runbook](generation-fence-recovery.md) |
| `INVARIANT_VIOLATION` | A final `CONFIRMED`/`REJECTED` order's participants violate I1–I4 (§6.8.6) | Correct the participant side, then `CLOSE` |

## 3. Act

```bash
curl -s -X POST -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -H "Idempotency-Key: $(uuidgen)" \
  -d '{"action":"RETRY","note":"Inventory DB restored after INC-123"}' \
  "http://localhost:8080/api/v1/admin/reconciliation-cases/<caseId>/actions"
```

| Action | Effect and guard |
|---|---|
| `RETRY` | Returns the case to `OPEN` for the next automatic run |
| `RETRY_REFUND` | Issues a new refund attempt (new `refundAttemptId`) for a `REFUND_FAILED` case |
| `HANDOFF_TO_CANCELLATION` | Atomic handoff of a `PLACEMENT` saga before `CONFIRMED`: new generation, both fences, compensation derived only from the fence snapshots |
| `QUARANTINE_SAGA` | Marks an unreadable or invalid saga `QUARANTINED` (status-only; raw history preserved) |
| `ASSIGN_INTENT` | After quarantine: starts a successor whose type comes from the **order state's owner**, never from the quarantined row |
| `CLOSE` | Fence-only control operation: fences both participants with the case as control operation, then resolves **only** if fresh queries prove the invariant |

Every action needs a note of at most 1 000 characters and an `Idempotency-Key`. The response is
stored with the action, in the same transaction. Re-sending the same key returns the stored
response and acts only once (F26). A `409` means a guard refused the action (for example a
handoff after `CONFIRMED`). It changed nothing.

## 4. Quarantine and intent assignment (F28, F34)

1. `QUARANTINE_SAGA`: the saga stops counting as active, and its rows stay unchanged for audit.
2. Choose:
   - `ASSIGN_INTENT` when the order still needs a saga. A `PENDING`…`INVENTORY_COMMITTED` order gets
     a `CANCELLATION` (to `CANCELLING`); a `CANCELLING`/`REFUND_PENDING` order gets the saga type
     that owns it. Only fences are emitted first, and steps are derived from their snapshots.
   - `CLOSE` when the participants already match the order's final state.
3. If the saga row cannot be read at all (F34), the order is frozen. Follow the
   [database recovery runbook](database-recovery.md) before any action.

## 5. Verify

- The case shows `RESOLVED` with a resolution (`COMPLETE`, `RESUME`, `HANDOFF`, `ASSIGN_INTENT`,
  `CLOSE`).
- The order reaches its saga's `target_outcome`.
- `reconciliation_cases_unresolved{status="AWAITING_OPERATOR"}` returns to 0. `PaymentOrderMismatch`
  clears when the repair saga completes or `CLOSE` proves the invariant.

Automated coverage: `ReconciliationIT` (every operator action and its guards, claim races, F38/F39,
CLOSE), `ReconciliationMatrixTest` (every decision cell), `ReconciliationPropertiesTest`.
