# CODEX_REVIEW.md — Code Review Protocol

This document defines how changes to the Distributed Commerce & Order Management Platform are reviewed — by an AI reviewer (e.g., Codex), Claude Code, or a human. It is the quality gate between "implemented" and "accepted".

Reviewers judge changes against:
- `PROJECT_SPEC.md` — requirements, contracts, order-state ownership matrix and invariants I1–I9 (§5.2.4), saga model and generation-fencing protocol (§6.2), failure matrix F1–F39 (§6.6), reconciliation (§6.8), reliability requirements R1–R12, phase scope, Paid Resource Policy (§1.3).
- `AGENTS.md` — coding rules, prohibited actions, Definition of Done.

---

## 1. Reviewer Mandate

1. **Find real defects first.** Correctness, data integrity, concurrency, security, and distributed-systems failure modes outrank style.
2. **Verify, don't assume.** Read the actual code and tests; run the build and tests when possible. A claim in a PR description is not evidence.
3. **Be specific and actionable.** Every finding names a file and line, describes a concrete failure scenario, and proposes a fix.
4. **Stay in scope.** Review the change against the current phase. Flag scope creep; do not request features from future phases.
5. **No rubber-stamping, no nitpick floods.** If nothing is wrong, say so. Group trivial style issues into one note.
6. **Read-only by default.** The reviewer reports findings; it does not modify code unless explicitly asked to apply fixes.
7. **Respect the Paid Resource Policy.** Reviews use only free/local tooling or the existing Claude Pro and ChatGPT subscriptions; never trigger anything that could incur additional cost.

---

## 2. Review Process

1. **Understand the intent.** Read the task/PR description and identify the phase, requirement IDs (R*), and failure scenarios (F*) involved.
2. **Map the change.** List touched modules; check for boundary violations (cross-service imports, shared DB access, unauthenticated internal calls).
3. **Build & test.** Run `./mvnw verify` (or the module-scoped command). Record pass/fail counts. If you cannot run them, state that explicitly.
4. **Walk the checklists** in §4 relevant to the change.
5. **Probe failure modes.** For each state-changing flow, ask: what if this crashes after commit but before publish? What if the message arrives twice, or the command is re-issued with a new `messageId`? Out of order? After the order is terminal? What if the outcome is unknown? What if two requests race? What if the lease expires? What if an old-generation command races a `FenceOrder`, arrives after a fence, or a fence acknowledgement is lost/duplicated?
6. **Check tests prove the claim.** Do tests fail if the fix is reverted? Do concurrency tests actually run in parallel against real PostgreSQL? Does each affected F-scenario have a recovery test?
7. **Write the report** in the format in §5 and give a verdict per §3.2.

---

## 3. Severity and Verdicts

### 3.1 Severity Levels

| Severity | Meaning (examples) | Effect |
|---|---|---|
| **BLOCKER** | Data loss/corruption; overselling; double charge; a captured payment left on a cancelled/rejected order without refund or an open, alerted reconciliation case; **loss of saga intent** (any path letting a `CANCELLATION` or `REFUND` saga reach `CONFIRMED`, an order state changed by a non-owning saga type, two active sagas for one order, mutable `saga_type`/`trigger`/`target_outcome`, a stale-generation command creating a post-fence side effect, a participant accepting an invalid/skipped generation, or any payment/inventory command derived from a saga that failed intent validation); security vulnerability (incl. unauthenticated internal endpoint, login protection that can silently turn off); secret committed; service-boundary violation; broken build; failing or disabled tests; **missing Flyway migration, edited merged migration, or any schema incompatibility that fails `ddl-auto=validate` or prevents startup**; a cost-incurring action taken without human approval | Verdict **BLOCKED**. Cannot be approved or merged until fixed **and independently re-reviewed** (§3.3) |
| **MAJOR** | Incorrect behaviour in a realistic scenario; missing idempotency or compensation; failure scenario without a defined/tested recovery path; non-transactional outbox write; missing required tests; field/setter injection in production code; hard-coded queue type; a persisted deadline, lease, or expiry computed or compared with JVM time instead of database time; a successor issuing compensation before both participant fence acknowledgements are durable | Verdict **REQUEST CHANGES**. Blocks approval and merge until corrected and the fix is verified by the reviewer |
| **MINOR** | Maintainability, unclear naming, missing docs/OpenAPI detail, weak assertions, non-critical observability gaps | Does not block approval. Must be fixed or tracked as an issue before the phase exit review |
| **NIT** | Style, formatting, wording | Optional |

Each finding also carries a confidence: **CONFIRMED** (reproduced or provable from code) or **PLAUSIBLE** (likely, not proven — explain what would confirm it). A PLAUSIBLE BLOCKER/MAJOR still blocks until it is confirmed or disproven with evidence.

### 3.2 Verdict Rules (applied in order, no discretion)

1. Any BLOCKER → **BLOCKED**.
2. Otherwise, any MAJOR → **REQUEST CHANGES**.
3. Otherwise, any MINOR or NIT → **APPROVE WITH COMMENTS**.
4. Otherwise → **APPROVE**.

Only APPROVE and APPROVE WITH COMMENTS permit merging.

### 3.3 Re-review Requirements

- **After BLOCKED:** the fix must be re-reviewed **independently**: by a human, or by a fresh review session that did not author the fix, using this protocol from §2 step 1 on the full change, not just the diff of the fix. The BLOCKER is closed only when that re-review confirms it with evidence (test name, command output).
- **After REQUEST CHANGES:** the reviewer verifies each MAJOR fix (with its regression test) before changing the verdict.
- A verdict can only improve after re-review; it is never changed by the implementing agent.

---

## 4. Review Checklists

### 4.1 Architecture & Boundaries
- [ ] No service accesses another service's database, schema, or JPA entities.
- [ ] No domain logic in `platform/*` shared modules; shared modules contain contracts/plumbing only.
- [ ] Sync calls are read-only lookups with timeouts, circuit breakers, and bounded retries; state changes across services go through messaging.
- [ ] No 2PC/XA; no network calls (HTTP/broker) inside DB transactions.
- [ ] Significant decisions captured as ADRs.

### 4.2 Saga Orchestration (`PROJECT_SPEC.md` §5.2, §6)
- [ ] Each saga transition updates state and enqueues the next command(s) in **one local transaction** via the outbox.
- [ ] Completion is sequential: `CommitInventory` before `CapturePayment`.
- [ ] **Uncertainty rule:** before commit, compensations may run after the retry budget; from commit onwards, the code resolves the outcome (re-issue → status query) before compensating — never compensates on an unknown outcome.
- [ ] Order transitions respect the ownership matrix (§5.2.1): only the active owning saga changes an order state; the only ownership transfers are handoff `PLACEMENT → CANCELLATION` (before `CONFIRMED`) and refund succession `CONFIRMED → REFUND_PENDING` (§5.2.2); every ownership transfer follows the generation-fence protocol before business commands; succession matches §6.2.2 (I6, I7); invalid transitions are rejected and unit-tested.
- [ ] Order state, saga status (`RUNNING`/`SUSPENDED`/`COMPLETED`/`HANDED_OFF`/`QUARANTINED`), and case status (`OPEN`/`CLAIMED`/`AWAITING_OPERATOR`/`RESOLVED`) are separate columns with the transitions of §6.2.4 and linkage I8; `saga_type`, `trigger`, `target_outcome`, and saga generation immutable; `current_step` and `saga_step` persisted (§6.2.3).
- [ ] Handoff is one transaction exactly as §6.2.6 (order row locked, `PLACEMENT` → `HANDED_OFF` before `CANCELLATION` insert, order generation incremented, both `FenceOrder` commands written to outbox, partial unique index as backstop); compensation steps are derived only from authoritative post-fence participant snapshots; no compensation before both fence acknowledgements; concurrent triggers covered (F31).
- [ ] Every running saga has deadlines; exhausted recovery suspends the saga and opens a reconciliation case (order state unchanged) with event, metric, and alert — never a silent stuck order.
- [ ] Replies are applied only when `sagaId`, `sagaGeneration`, active saga, and `step=IN_FLIGHT` all match; stale-generation, duplicate, late, and conflicting replies follow the spec and never cross saga types.
- [ ] Saga resumes after restart from persisted state alone.
- [ ] Every affected failure scenario F1–F39 has a defined recovery path and an automated test (R10); property-based intent and stale-command tests cover I1–I9 and R11–R12.


### 4.2.1 Saga-Generation Fencing (mandatory; `PROJECT_SPEC.md` §5.2.4 I9, §6.2.5–§6.2.6)

- [ ] Every order has a monotonic `saga_generation`; every saga and every participant command/reply carries the exact generation. Initial placement starts at generation 1 with expected predecessor generation 0.
- [ ] Every saga, including initial `PLACEMENT`, begins at `FENCE_PARTICIPANTS`; it sends `FenceOrder` to Inventory and Payment in parallel and issues no business command until both `OrderFenced` acknowledgements are durable and verified.
- [ ] A participant serializes `FenceOrder` and business commands on the same per-order fence row. A command at a lower generation is rejected before any business effect; same-generation duplicates are idempotent; only an authenticated fence for the exact next generation may advance the participant. Generations are never skipped.
- [ ] If an old command commits before the fence, its effect is included in the fence's authoritative snapshot. If the fence commits first, the old command is rejected. Test both interleavings against real PostgreSQL (F36/F37).
- [ ] Ownership transfer, repair, quarantine intent assignment, and fence-only case closure increment the order generation exactly once and fence both participants. Successor compensation is derived only from both post-fence snapshots; pre-fence queries are advisory.
- [ ] A missing/lost/duplicate fence acknowledgement is safely retried with the same operation/generation; no compensation or case closure occurs until both acknowledgements are durable (F38).
- [ ] A participant generation ahead of, behind unexpectedly, or otherwise inconsistent with the order causes a reconciliation conflict/operator case; do not skip generations, guess participant state, or issue business commands (F39).
- [ ] Reconciliation validates `sagaGeneration` on commands and replies, verifies participant generation, and resumes persisted fence steps after restart. A stale reply cannot advance a successor saga.
- [ ] Lost replies are reconstructed only from an immutable participant operation receipt matching the exact issued `(orderId, sagaGeneration, sagaId, step, operationKey)`, with a consistent post-fence participant snapshot; aggregate state alone never proves command success. Reconstructed outcomes are persisted as `SUCCEEDED`/`FAILED` with `outcome_source=RECONCILIATION`, receipt identity/version, and the owning saga's legal order transition. Tests cover every command, restart, duplicate reply, prior-generation effect, missing/mismatched receipt, and still-pending operation.
- [ ] Metrics/alerts cover fence duration/failure, participant-generation mismatch, and stale-command rejection; dashboards and runbooks make unresolved fencing visible.

### 4.3 Payment Lifecycle (`PROJECT_SPEC.md` §4.6, §5.3)
- [ ] Payment transitions match §5.3; commands are fenced by `(orderId, sagaGeneration)` and idempotent by their specified business operation key. Refund operations additionally use `refundAttemptId`: retries of the same attempt reattach/replay its outcome; a new attempt is created only after an explicitly authorized retry of a permanently failed attempt.
- [ ] Never duplicate the same authorization, capture, void, or refund attempt. A later authorized refund retry after `REFUND_FAILED` uses a new `refundAttemptId`; it must not be confused with a second delivery of the original attempt.
- [ ] `VoidPayment` on unknown order writes a `VOIDED` tombstone; late authorization is declined (`ORDER_VOIDED`). Fence tombstones are per order and generation; stale-generation commands are rejected before business effects.
- [ ] `VoidPayment` on a captured payment is rejected with `ALREADY_CAPTURED` and the orchestrator refunds.
- [ ] Invariants I1–I5 and final-state semantics (§5.2.3) hold (R5): `CANCELLED` may carry payment `REFUNDED` but never `CAPTURED`/`REFUND_PENDING`/`REFUND_FAILED`; cancellation after capture refunds inside the `CANCELLATION` saga and the order stays `CANCELLING` until `PaymentRefunded`; `REFUNDED` is reserved for refunded `CONFIRMED` orders.
- [ ] Refund permanent failure → payment `REFUND_FAILED` + reconciliation case `REFUND_FAILED` (`AWAITING_OPERATOR`) + alert; order stays `CANCELLING`/`REFUND_PENDING`.

### 4.4 Inventory, Leases & Reconciliation (`PROJECT_SPEC.md` §4.4, §5.4, §6.5, §6.7, §6.8)
- [ ] Reservation is all-or-nothing, lock ordering is consistent (sorted SKUs), DB constraints enforce `0 ≤ reserved ≤ onHand`.
- [ ] Commit only from `RESERVED`; commit and lease sweeper serialize on the row lock (race tested).
- [ ] `ReleaseInventory` on unknown order writes a tombstone; `RestockInventory` compensates committed stock.
- [ ] `leaseExpiresAt = orderCreatedAt + pre-commit-deadline + safety-margin`; startup validation of all §6.7 rules (R9), including `safety-margin ≥ required-commit-lease`; the first `CommitInventory` is issued only after the §6.7.2 lease check, otherwise `INSUFFICIENT_LEASE` handoff (F35).
- [ ] Lease expiry after payment authorization follows §6.5 (wait for definitive commit reply → handoff → `VoidPayment` → `CANCELLED`).
- [ ] Reconciliation follows §6.8.2: claim lease, intent validation (§6.8.3), participant queries **outside** DB transactions with service tokens, apply in one transaction with version checks on case, saga, and order. Reconciliation also checks participant generations against the order generation; a behind participant is fenced before any business command, while an ahead/inconsistent participant becomes `INTENT_CONFLICT`/`AWAITING_OPERATOR`.
- [ ] Decision matrices (§6.8.4) are selected by the persisted `saga_type`, run pre-checks C0–C4 first, and cover every payment × reservation combination; only `PLACEMENT` cell `PC×RC` can yield `CONFIRMED`, with all placement conditions checked; conflicts and invalid intent go to `AWAITING_OPERATOR` with no automatic action; intent is never inferred from participant states; every issued command follows outcome codes O1–O8 and completion rules K1–K3 (a successful refund in a `CANCELLATION` ends `CANCELLED`, in a `REFUND` ends `REFUNDED`).
- [ ] Corrupted intent fails closed (§6.8.8): no command from a saga that failed validation, creation guard treats unreadable statuses as active, quarantine snapshots before the version-checked `QUARANTINED` update, and `ASSIGN_INTENT` derives the saga type from the order-state owner only. Quarantine does not recall already-published commands; successor assignment fences both participants and uses post-fence snapshots.
- [ ] Operator actions (§6.8.5) are ADMIN-only, idempotent (`Idempotency-Key`), audited, and guarded by the same decision tables; `HANDOFF_TO_CANCELLATION`, `ASSIGN_INTENT`, and fence-only `CLOSE` must complete the required two-participant fencing before compensation or case closure; the invariant sweep (§6.8.6) repairs final orders without changing their state.

### 4.5 Outbox & Messaging
- [ ] All event/command publication goes through the outbox — no direct `RabbitTemplate` sends in business code.
- [ ] Relay uses three stages: durable claim/lease transaction; publish + wait for publisher confirm outside every DB transaction; conditional completion/retry transaction using the same claim token. No DB connection, transaction, or row lock is held during broker I/O.
- [ ] Claim expiry recovers crashes before publish; ambiguous publish/confirm crashes may duplicate delivery and are safe through consumer idempotency; stale claim owners cannot complete a newer claim.
- [ ] Per-aggregate ordering is preserved: later unpublished rows for an aggregate are not published ahead of an earlier unpublished/claimed row. Multiple relay instances are tested against real PostgreSQL and RabbitMQ.
- [ ] RabbitMQ topic permissions enforce the publisher matrix in `PROJECT_SPEC.md` §7.1/§9.2. Only `order-service` can publish `inventory.fence` and `payment.fence`; participant services do not trust the envelope `producer` field as authentication. Unauthorized-publisher tests prove generation cannot be advanced by another service identity.
- [ ] Envelope fields populated: `messageId`, `messageType`, `schemaVersion`, `correlationId`, `causationId`, trace context.
- [ ] Contract changes are additive or versioned; `docs/events.md` updated.
- [ ] Consumers ack only after the local transaction commits.
- [ ] Transient vs permanent errors classified; bounded retries with backoff; DLQ configured for every queue; participants reply only with definitive outcomes.
- [ ] Poison messages cannot block a queue.
- [ ] Queues are quorum queues from the central topology; no service declares topology or selects a queue type; failures settled with `basic.reject`; queue-type/name changes use new queues.

### 4.6 Idempotency
- [ ] Consumers insert into `processed_message` in the same transaction as the business effect.
- [ ] Re-issued commands (new `messageId`) re-emit the recorded outcome via business-key idempotency.
- [ ] `Idempotency-Key` APIs: same key+payload → same response; same key+different payload → 422; in-flight duplicate → 409; failed-before-completion → retryable; tested concurrently.

### 4.7 Concurrency & Data Integrity
- [ ] Read-modify-write on shared rows uses conditional `UPDATE … WHERE`, `@Version`, or explicit locks.
- [ ] Optimistic-lock failures are retried or surfaced correctly, not swallowed.
- [ ] Concurrency tests use real PostgreSQL, real parallelism (latches/executors), and assert invariants (R1), not just "no exception".

### 4.8 Persistence & Migrations
- [ ] Every schema change has a new Flyway migration; merged migrations are unchanged (violation = BLOCKER).
- [ ] `ddl-auto=validate` passes and the service starts against a freshly migrated database (failure = BLOCKER).
- [ ] Indexes exist for lookups and scheduler queries (e.g., `outbox(published_at, created_at)`, `saga_step(status, step_deadline_at)`, `saga_instance(status, window_deadline_at)`, `reconciliation_case(status, next_attempt_at)`, `reservation(status, lease_expires_at)`).
- [ ] Persisted deadlines, leases, expiries, fence deadlines, and claim leases are computed and compared in SQL with database time (`PROJECT_SPEC.md` §6.7.1); JVM `Clock` is not authoritative for persisted distributed timing.
- [ ] No N+1 queries in list endpoints; pagination bounded.
- [ ] Money uses `BigDecimal`/`numeric`, time uses UTC `timestamptz`.

### 4.9 Security
- [ ] Every non-public endpoint requires authentication; RBAC and ownership checks present and tested (including "other customer's order" → 404).
- [ ] JWT validation checks signature, `exp`, `iss`, `aud`; keys from JWKS, no hard-coded keys.
- [ ] **Service-to-service:** every `/internal/**` endpoint requires `ROLE_SERVICE` + the specific scope + matching `aud`; user tokens rejected there; service tokens rejected on user endpoints; client secrets only from env vars, hashed at rest; gateway never routes `/internal/**` or `/oauth2/token`.
- [ ] Each service uses its own PostgreSQL role and RabbitMQ user with least-privilege permissions.
- [ ] **Login protection:** account lockout persisted in PostgreSQL; Redis-backed IP throttling and gateway rate limiting fall back to local in-memory limiters (never unlimited on auth routes) with warning, metric, and alert; tested with Redis down.
- [ ] Passwords hashed with BCrypt/Argon2; never logged or returned; generic auth error messages (no enumeration).
- [ ] Input validated and bounded; sort fields whitelisted; no string-built SQL.
- [ ] No secrets in code, config, tests, Compose files, or logs; `.env` ignored; `.env.example` placeholders only.
- [ ] Error responses leak no stack traces, SQL, or internals; actuator exposure minimal.
- [ ] Client-supplied internal headers stripped at the gateway.
- [ ] New dependencies are free/OSS, licence-compatible, and free of known critical CVEs.

### 4.10 Caching & Rate Limiting
- [ ] Cache keys versioned/namespaced, TTLs set, eviction on writes; stale-read window acceptable and documented.
- [ ] Redis outage degrades gracefully per R7 and is tested.
- [ ] Rate limits keyed correctly (user vs IP), return 429 + `Retry-After`, stricter on auth endpoints.

### 4.11 Observability
- [ ] Structured logs with `traceId`, `correlationId`, and business IDs; no PII/secrets; appropriate levels.
- [ ] Trace context propagated across HTTP **and** AMQP.
- [ ] New flows emit the metrics in `PROJECT_SPEC.md` §10 (including reconciliation, lease expiry, and limiter-fallback metrics); labels are low-cardinality (no IDs as labels).
- [ ] Alerts exist for DLQ, outbox lag, unresolved reconciliation cases (critical when `AWAITING_OPERATOR`), payment/order mismatches, lease expiry, and limiter fallback.
- [ ] Health/readiness reflects real dependencies.

### 4.12 API Quality
- [ ] Versioned paths, correct status codes (201/202/204/400/401/403/404/409/422/429/503), RFC 9457 errors with `correlationId`.
- [ ] OpenAPI annotations complete (schemas, examples, error responses, security requirements); internal endpoints excluded from public docs.
- [ ] Async endpoints return 202 + `Location`.

### 4.13 Testing
- [ ] Tests exist at the right layers (`PROJECT_SPEC.md` §14) and include failure paths, including old-command-versus-fence races, stale commands after fencing, lost replies reconstructed from exact participant operation receipts, outbox claim/publish/complete crash windows, stale claim tokens, per-aggregate ordering, and unauthorized fence publishers.
- [ ] Integration tests use Testcontainers (no H2/embedded fakes).
- [ ] No `Thread.sleep` synchronization (Awaitility instead); no flaky timing assumptions; `Clock` injected for in-process time; database-time deadlines made due via fixtures relative to the database `now()` (`PROJECT_SPEC.md` §6.7.1).
- [ ] No disabled, skipped, or weakened tests; assertions are meaningful.
- [ ] Tests would fail if the behaviour under test were broken (sanity-check by reasoning or mutation).
- [ ] Coverage gate (≥ 80% on `domain`/`application`) met.

### 4.14 Code Quality
- [ ] Follows `AGENTS.md` §4–§5: records, no Lombok, typed config, no `System.out`.
- [ ] **Constructor injection only** in production code (`private final` fields, single constructor); no field or setter injection. Test classes may use framework-managed fields only (`@MockitoBean`, `@Container`, `@LocalServerPort`).
- [ ] No dead code, commented-out code, or TODOs without an issue reference.
- [ ] Names reveal intent; methods small; no unnecessary abstraction.
- [ ] Versions managed centrally in the BOM.

### 4.15 Infrastructure, Cost & Resource Budget
- [ ] Compose services have memory limits and health checks; totals stay within `PROJECT_SPEC.md` §13 budget.
- [ ] JVM flags appropriate for small containers; connection pools small.
- [ ] Images non-root, JRE-only, multi-stage/layered.
- [ ] CI workflows pin action versions, use least-privilege `permissions`, and stay within free tiers; main workflow builds images locally and does not push to GHCR by default.
- [ ] **Paid Resource Policy** (identical to `PROJECT_SPEC.md` §1.3) is respected:
  - No purchasing additional subscriptions or software licences.
  - No paid cloud infrastructure.
  - Existing Claude Pro and ChatGPT subscriptions may be used.
  - Prefer free, open-source and local tools.
  - Free tiers are acceptable.
  - Any action that could incur additional costs requires explicit human approval.

  A cost-incurring change without documented explicit human approval is a BLOCKER (§3.1).

---

## 5. Review Report Format

```markdown
# Review: <change title> (Phase <n>)

**Verdict:** APPROVE | APPROVE WITH COMMENTS | REQUEST CHANGES | BLOCKED
**Build/Tests:** <command> → <result, e.g. "312 tests, 0 failures"> | "Not run: <reason>"
**Requirements touched:** <e.g. R1, R5, R11–R12, I1–I9, F9, F36–F39, §6.8>
**Re-review of:** <previous review reference, or "initial review">

## Findings
### [BLOCKER][CONFIRMED] <short title>
- **Location:** `services/inventory-service/src/main/java/.../ReservationService.java:87`
- **Problem:** <what is wrong>
- **Failure scenario:** <concrete inputs/state → wrong outcome>
- **Suggested fix:** <specific change>

### [MAJOR][PLAUSIBLE] ...

## Test Gaps
- <missing scenario> → <suggested test>

## Positive Notes
- <what was done well — brief>

## Phase Exit Check (if applicable)
- [ ] Exit criteria from PROJECT_SPEC §16 met — evidence: <...>
```

The verdict is derived mechanically from the findings using §3.2.

---

## 6. Phase Exit Reviews

At the end of every phase (`PROJECT_SPEC.md` §16), perform a broader review in addition to per-change reviews:

1. Re-run the full build and test suite from a clean checkout.
2. Verify each exit criterion with evidence (test names, command output, dashboard screenshots where relevant).
3. Check the Compose stack starts healthy and measure memory usage (`docker stats`) against the budget.
4. Confirm docs (README, ADRs, events catalogue, runbooks) match the implementation.
5. Confirm no open BLOCKER or MAJOR findings remain, and every MINOR is fixed or tracked as an issue.
6. Confirm no cost was incurred without explicit human approval.

---

## 7. Applying Review Feedback (for implementing agents)

- Evaluate each finding on its technical merits — verify it before changing code. If a finding is wrong, reply with evidence instead of complying.
- Fix BLOCKER and MAJOR findings with a regression test for each.
- Do not batch unrelated refactors into review fixes.
- After fixes, re-run verification and respond per finding: **fixed** (with commit/test reference), **won't fix** (with reasoning; not allowed for BLOCKER/MAJOR without reviewer agreement), or **deferred** (MINOR/NIT only, with issue link).
- Request re-review per §3.3; never change a verdict yourself.

---

## 8. Review Log

Record completed phase reviews here (newest first).

| Date | Phase | Reviewer | Verdict | Notes |
|---|---|---|---|---|
| — | — | — | — | No reviews yet |
