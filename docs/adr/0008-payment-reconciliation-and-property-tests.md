# ADR-0008: Payment participant, reconciliation and property tests without jqwik

- **Status:** Accepted (Phase 5, 2026-12-06; implements `PROJECT_SPEC.md` §4.6, §5.3, §6.3, §6.8 and
  the Phase 5 exit criteria R5, R11, R12)
- **Scope:** `payment-service`; `order-service` packages `com.dcp.order.reconcile` and
  `com.dcp.order.domain`; the `order-service` client registration in `identity-service`; the
  shared test-JVM limits in `platform-bom`

## Context

Phase 5 adds the payment participant and reconciliation, the process that resolves a saga the
orchestrator cannot finish on its own. The specification fixes these parts:

- the run order: claim → validate → observe → apply;
- the pre-checks C0–C4;
- every cell of the L, X and Y matrices;
- the operator actions;
- the invariant sweep;
- quarantine.

It leaves these choices open:

1. how the order service observes participants, and what counts as proof of a lost reply;
2. where the decision logic lives and how it is tested;
3. how the "property-based" exit criteria are met, given that jqwik was deferred in ADR-0001;
4. how a fence-only `CLOSE` is acknowledged;
5. how the test JVMs fit the 8 GB host.

## Decision

### 1. Observation and proof

**How the order service observes participants.**
- Reconciliation calls `GET /internal/v1/reservations` and `GET /internal/v1/payments` with service
  tokens, using audience `inventory-service` with scope `inventory.reservations.read`, and audience
  `payment-service` with scope `payment.payments.read`. The identity registration of
  `order-service` gains the payment audience and scope.
- The calls run outside any transaction and are bounded by `status-query-timeout`.
- A participant that cannot answer in time is *unreachable* (C2).

**What proves a lost reply.** A receipt proves an outcome only if it matches the step exactly:
- the generation, saga id, step and operation key all match;
- the command type is the step's own;
- the outcome is that command's definitive reply;
- the resulting state is the participant's current state, or a state only a later command of the
  same order could produce (`StepReceipts`).

**Where proven outcomes are recorded.**
- The outcome goes on the step with `outcome_source = RECONCILIATION`, together with the receipt id
  and the participant's version.
- `StaleSagaCommandRejected` and other commands' receipts prove nothing.

### 2. A pure decision function

`ReconciliationMatrix.decide(Facts)` is a pure function:
- it runs C3, then C4;
- it then applies the matrix of the saga's type;
- it returns the kind, the cell name, the commands, the state the order moves to when the decision
  is applied, and the final outcome.

`ReconciliationService` does everything with side effects:
- it claims the case;
- it validates intent with `IntentValidation` (V1–V5);
- it observes the participants;
- it handles C0;
- in one apply transaction it locks the order, re-checks the order, saga and case versions seen
  at claim time, persists the proofs and carries out the decision.

A run whose claim was taken over, or whose versions changed, applies nothing (F25, F26). Other
choices:
- A "resume" can only move a placement forward.
- Superseded compensation steps are closed `FAILED` with outcome `SUPERSEDED:<cell>`, never
  `SUCCEEDED`.
- `CONFIRMED` is reachable only through L20.

**A pending refund never settles for a fenced-out generation (§4.6, §5.3).**
- The refund completer locks the order's fence first. It settles an attempt only if the attempt's
  generation is the order's accepted generation; otherwise the attempt stays pending and the
  payment is unchanged. The due-attempt query skips such attempts.
- The successor's fence snapshot shows `REFUND_PENDING`, so its compensation sends
  `RefundPayment`. At the accepted generation that command adopts the pending attempt: it takes
  over the attempt's saga, step, operation key and generation, and a `REFUND_ADOPT` operation is
  recorded. The same refund then completes and answers the successor. Its receipt carries the
  successor's identity. There is never a second refund (F32).
- A completion that commits first is visible in the fence snapshot as `REFUNDED`, and the
  successor's `RefundPayment` is answered from that state.
- Tests in `PaymentCommandsIT` cover both lock orders deterministically: the second transaction is
  released only once PostgreSQL shows it waiting on the fence row.

**Operator actions are atomic with their audit record (§6.8.5).**
- The stored response (actor, `Idempotency-Key`, action, note, response) is written in the same
  transaction that applies the action's effects, so an action never takes effect without it.
- A concurrent request that stored the same key first rolls this one back; it then replays the
  stored response.
- A lost claim changes nothing and is not stored.
- Notes are limited to 1,000 characters, the size of every `note` column.

### 3. Property tests: exhaustive enumeration plus a seeded `Random`

jqwik is still not an approved dependency (ADR-0001), so no unverified artifact is added. Each
property is checked twice.

**Exhaustive enumeration** of the finite input space that matters (`ReconciliationPropertiesTest`).
It covers every combination of:
- saga type;
- owned order state;
- the status of each business step (absent, `PENDING`, `IN_FLIGHT`, `SUCCEEDED`, `FAILED`);
- payment state;
- reservation state;
- four boolean flags.

That is more than 3.8 million cases. It also covers type × trigger × predecessor for succession
(V2).

**Seeded-random sampling** adds partial issued-step histories, which reach C4.
- `ReconciliationPropertiesTest` samples the matrix facts.
- `StaleCommandInterleavingIT` runs random interleavings of successor fences and current or
  superseded business commands against the real payment participant.
- The seed is printed on failure and can be pinned with `-Ddcp.property.seed`.

Properties asserted:
- `CANCELLATION` and `REFUND` never produce `CONFIRMED`.
- Only L20 produces `CONFIRMED`, and only with proven commit and capture.
- Commands belong to the saga type and match the participant state.
- Conflicts issue nothing.
- Pre-checks always win.
- Decisions are deterministic.
- At payment:
  - a stale command never changes the payment;
  - the accepted generation only grows, by exactly one per accepted fence;
  - an order never has two pending refunds.

### 4. Fence-only `CLOSE`

- `CLOSE` increments the generation and emits `FenceOrder` to both participants with
  `sagaId = null` and `caseId` as the control operation. The case records the fence generation and
  each participant's acknowledgement status.
- The order service routes fence replies with `sagaId = null` to `CaseFenceHandler`.
  - When both acknowledgements are recorded, the case becomes due.
  - A rejection marks the case `INTENT_CONFLICT`.
- Unacknowledged fences are re-issued with the same generation after `step-timeout` (F38).
- A run, or a repeated `CLOSE`, re-queries both participants and resolves the case only if I1–I4
  hold at the fence generation.

### 5. Bounded test JVMs

An unbounded forked test JVM defaults to a quarter of host RAM. During Phase 5 it exhausted native
memory while Testcontainers ran. `platform-bom` therefore sets `argLine` (read by Surefire and
Failsafe):
- 640 MB heap;
- capped metaspace and code cache;
- the serial collector.

Maven itself runs with `MAVEN_OPTS=-Xmx384m`. Modules are verified one at a time, and each run is
checked to leave no containers behind.

## Consequences

- Every matrix cell, pre-check, invariant and intent rule has a unit test. Lost replies, budgets,
  claims, operator actions, refund succession, the sweep and `CLOSE` have integration tests against
  PostgreSQL and RabbitMQ.
- If jqwik is approved later, the enumerations can become generators without changing the
  properties.
- Participant snapshots are trusted only after both fences of the active generation are verified
  (C0). Before that, observations are recorded as advisory only.
