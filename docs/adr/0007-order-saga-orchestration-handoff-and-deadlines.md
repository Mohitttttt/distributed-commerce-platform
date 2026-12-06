# ADR-0007: Order saga orchestration, handoff, deadlines and Phase 4 deviations

- **Status:** Accepted (Phase 4, 2026-12-06; implements `PROJECT_SPEC.md` §4.5, §5.2, §6.1–§6.7 in
  `order-service`, plus a route-aware inbox in `common-messaging`)
- **Scope:** `order-service`; `com.dcp.messaging.inbox`; `com.dcp.events.payment`, `com.dcp.events.order`

## Context

Phase 4 delivers the orchestrator. The specification fixes the state machines, the ownership
matrix, fencing before business commands, the succession rules and the timing invariants. It leaves
these choices open:

1. which identifiers a saga's commands carry;
2. when step rows are created and how a successor learns what to compensate;
3. what the scheduler does when a step's attempt budget runs out;
4. how replies that do not match the active saga are handled;
5. how one queue receives the same message type from two participants;
6. what is deferred to Phase 5, when Payment and reconciliation exist.

## Decision

### 1. Identifiers

- **Fence.** `controlOperationId` = `sagaId`, and the fence's operation key is the `sagaId`. A
  re-issued fence is therefore the same control operation, and the participant answers it
  idempotently.
- **Business steps.** The operation key is `sagaId:STEP`, which is stable across re-issues.
- **Refunds.** The operation key is a fresh UUID that is also the `refundAttemptId`, so a later
  refund attempt is a different operation.
- **Envelope.** Commands and events go through the outbox with aggregate `Order` / `orderId`, so
  everything about one order is published in order. `correlationId` = `orderId`; `causationId` is
  the reply's `messageId`, or null for API and scheduler actions.

### 2. Steps and the compensation plan

- **Creation.** A saga starts at `FENCE_PARTICIPANTS` with two `IN_FLIGHT` fence steps. Business
  steps are inserted lazily, when they are armed.
- **Arming.** No business command is written until both fences are acknowledged at the saga's
  generation with its `controlOperationId`.
- **Handoff.** One transaction does all of the following:
  - locks the order row;
  - checks `Succession.requireHandoff` against the §5.2.2 trigger table;
  - marks the placement `HANDED_OFF`;
  - increments `orders.saga_generation` and appends an `order_generation_event`;
  - moves the order to `CANCELLING`;
  - inserts the `CANCELLATION` saga with its predecessor and trigger;
  - writes only the two new fences.
- **Compensation.** When both fences are back, `CompensationPlan.derive` combines the
  predecessor's step statuses with both fence snapshots:
  - `RESTOCK` if the commit succeeded or the snapshot says `COMMITTED`, otherwise `RELEASE`;
  - `REFUND` if the capture succeeded or the payment is `CAPTURED` / `REFUND_PENDING` /
    `REFUND_FAILED`;
  - `VOID` if an authorization was ever issued or any payment exists;
  - otherwise the step is `NOT_REQUIRED`.

  This covers effects the predecessor never saw (F36). The snapshots are stored in
  `saga_step.reply_payload` of the fence steps.
- **Captured funds.** `PaymentVoidRejected(ALREADY_CAPTURED)` fails the void step and arms
  `REFUND_PAYMENT` in the same cancellation. The order becomes `CANCELLED` only when every
  compensation has succeeded.

### 3. Deadlines (database time only)

All deadline comparisons use the database's `now()`. The JVM clock is never used (§6.7.1). The
scheduler handles each item in its own transaction, under the order-row lock, and re-checks
everything there.

| Situation | Action |
|---|---|
| Step deadline passed, attempts left | Re-issue the same command (same operation key), `attempts + 1` |
| `RESERVE_INVENTORY` exhausted | Handoff `RESERVE_ATTEMPTS_EXHAUSTED` |
| `AUTHORIZE_PAYMENT` exhausted | Handoff `AUTHORIZE_ATTEMPTS_EXHAUSTED` |
| Fence, commit or capture exhausted | Case `OUTCOME_UNRESOLVED` (`OPEN`), saga `SUSPENDED`. The outcome is never guessed |
| Compensation step due | Re-issue with exponential backoff and jitter until the compensation-retry window closes, then case `RETRY_WINDOW_EXHAUSTED` |
| Placement past `pre-commit-deadline` before `CommitInventory` | Handoff `PRE_COMMIT_DEADLINE`, but never while the placement is still at `FENCE_PARTICIPANTS` |
| Both generation-1 fences acknowledged after the pre-commit deadline | Handoff `PRE_COMMIT_DEADLINE` instead of arming `ReserveInventory` |
| `PaymentAuthorized` with lease < `required-commit-lease` | Mark the step succeeded, handoff `INSUFFICIENT_LEASE` (F35) |

**No handoff before generation 1 is fenced.** A successor fence expects the participant to have
accepted the predecessor's generation. If the placement handed off while a generation-1 fence
was still unacknowledged (a scheduler restart with both deadlines overdue, or an early customer
cancel), the participant would still be at generation 0, would reject the generation-2 fence as
`GENERATION_MISMATCH`, and the cancellation would falsely become an intent conflict. So:

- the pre-commit deadline is not evaluated at `FENCE_PARTICIPANTS`; overdue fences are re-issued
  instead;
- a customer cancel at that stage is recorded in `saga_handoff_request` and answered 202;
- once both fences are acknowledged, a recorded request (or a passed pre-commit deadline) hands off
  instead of arming the reservation;
- fences that never complete exhaust their attempts and open `OUTCOME_UNRESOLVED`, as above.

**Startup checks.** `SagaTimings` refuses to start unless all of these hold:

- `safety-margin ≥ required-commit-lease`;
- `pre-commit-deadline ≥ 2 × step-timeout × max-step-attempts`;
- `authorization-ttl > pre-commit-deadline + safety-margin + outcome-resolution-window`;
- `claim-ttl > 2 × status-query-timeout`.

### 4. Replies that do not match

A reply advances the saga only if all of these hold:

- its `sagaId` is the active saga;
- its generation is that saga's generation;
- its step is `IN_FLIGHT` in that saga.

Otherwise it is recorded in `participant_observation` and nothing else changes:

| Disposition | When |
|---|---|
| `STALE_SAGA` | Another saga or generation |
| `DUPLICATE` | Step already final |
| `UNKNOWN_ORDER` | No such order |
| `SUSPENDED_SAGA` | The saga is suspended |
| `INFORMATIONAL` | Expiry notice that is not acted on |
| `PARTICIPANT_STALE_REJECTION` | Stale rejection of a non-active step |

**Intent conflicts.** These open an `INTENT_CONFLICT` case (`AWAITING_OPERATOR`) and suspend the
saga:

- an `OrderFenceRejected`;
- a fence acknowledged at another generation or `controlOperationId`;
- a `StaleSagaCommandRejected` for the active in-flight step.

A case never changes the order's status. It emits `OrderReconciliationRequired`.

**Suspended sagas.** While a saga is suspended, compensation outcomes are still recorded on their
steps, so an operator sees the truth. Everything else becomes an observation.

### 5. Route-aware inbox

Inventory and Payment both send `OrderFenced`, `OrderFenceRejected` and
`StaleSagaCommandRejected` to `order.replies.q`, with different routing keys.

- `InboxHandlers` now allows one type under several routes; only a duplicate
  (type, exchange, routing key) is rejected.
- The dispatcher selects the handler by the delivery's route:
  - an unknown type is rejected;
  - a known type under an unexpected route is rejected with both routes named.
- Single-route types behave exactly as before.

### 6. Customer API

- **Create.** `POST /api/v1/orders` requires `Idempotency-Key`.
  - Same key and same body → the stored response, with `Idempotent-Replayed: true`.
  - Same key and a different body → 422.
  - Catalog unavailable → 503 with `Retry-After`, and the key stays retryable.
- **Read.** `GET` by id and the paged list return only the caller's orders; others get 404.
  Admins can read any order.
- **Cancel.** `POST /{id}/cancel`:
  - 202 when it hands off, when the order is already cancelling, or when the cancel is recorded
    because the placement is still fencing (applied as soon as both fences are back);
  - 409 once the order is past `INVENTORY_RESERVED`, or while a case is open.

## Deviations in Phase 4 (closed in Phase 5)

- **No status queries.** An exhausted fence, commit or capture opens `OUTCOME_UNRESOLVED`. The
  reconciliation job that queries participant status and decides is part of Phase 5.
- **No Payment yet.** No payment-service exists yet, so payment commands are published to a
  provisioned queue with no consumer. Tests play Payment as a test double. The order-service
  client's `payment.payments.read` scope is added with Payment.
- **No admin endpoints.** Admin refund, operator handoff and case-resolution endpoints come with
  reconciliation in Phase 5. The triggers `RECONCILIATION_DECISION` and `OPERATOR_HANDOFF` are
  already accepted by the domain rules.

## Consequences

- **Known race.** A cancellation fence can reach a participant before a delayed generation-1
  fence. The participant then rejects the old fence. If the placement is still active at that
  moment, the rejection opens an `INTENT_CONFLICT` case for an operator instead of being silently
  ignored. This is deliberate: a fence disagreement is never auto-resolved.
- **Database backstops.** Two rules hold even against a bug in the engine:
  - the partial unique index `saga_one_active_per_order` (one active saga per order);
  - the `saga_instance_guard` trigger (immutable intent, final statuses).

  Generation history is append-only.
