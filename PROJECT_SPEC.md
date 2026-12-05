# PROJECT_SPEC.md — Distributed Commerce & Order Management Platform

| | |
|---|---|
| **Status** | Architecture approved — Phase 0 foundation in progress. |
| **Owner** | Project author |
| **Audience** | Engineers, AI coding agents, reviewers |
| **Related** | `AGENTS.md` (working agreement), `CODEX_REVIEW.md` (review protocol) |

**Revision note (v1.2):** clarifies reconciliation adoption of participant effects when replies are lost, durable outbox claim/publish/complete transaction boundaries, and broker-enforced authorization for generation-fence messages. The v1.1 generation-fencing and saga-ownership rules remain unchanged.

---

## 1. Purpose

Build an advanced, portfolio-quality distributed backend that demonstrates real-world software engineering: microservice decomposition, distributed transactions without 2PC, event-driven architecture, reliability under failure, security, testing depth, and observability. The system must be **runnable end-to-end on a Windows laptop with 8 GB RAM** using free, open-source, local tooling (see §1.3).

### 1.1 Goals

- G1. Seven independently deployable services with clear responsibilities and **database-per-service** ownership.
- G2. Correct, observable, recoverable **placement, cancellation, and refund sagas** that never oversell inventory, never confirm an order after cancellation takes ownership, and never leave captured funds on a cancelled order without a refund or an explicit, alerted reconciliation state.
- G3. **At-least-once messaging with effectively-once processing** via transactional outbox + idempotent consumers.
- G4. Production-grade cross-cutting concerns: JWT/RBAC for users **and** services, validation, rate limiting, brute-force protection, structured logs, correlation IDs, tracing, metrics, dashboards.
- G5. A test suite that proves the hard properties: concurrency safety, idempotency, compensation, reconciliation, and recovery.
- G6. Reproducible local environment (Docker Compose), CI on GitHub Actions, and a later Kubernetes/Helm deployment.

### 1.2 Non-Goals

- Real payment processing, PCI-DSS scope, or storing card data (payments are simulated).
- Frontend/UI (OpenAPI/Swagger UI is the interaction surface).
- Multi-region deployment, multi-tenancy, or full search engine integration.
- Real email/SMS delivery (notifications are simulated; a local SMTP catcher may be used).
- Partial fulfillment, shipping, or returns logistics.

### 1.3 Paid Resource Policy

This policy is binding for all humans and agents working on the project. It is repeated verbatim in `AGENTS.md` and enforced by `CODEX_REVIEW.md`.

- No purchasing additional subscriptions or software licences.
- No paid cloud infrastructure.
- Existing Claude Pro and ChatGPT subscriptions may be used.
- Prefer free, open-source and local tools.
- Free tiers are acceptable.
- Any action that could incur additional costs requires explicit human approval.

Consequences for this project: runtime components run locally in Docker; CI uses available GitHub Actions free-tier capacity; image publishing is optional and disabled by default (local image builds are sufficient); the Kubernetes phase uses a local cluster (kind/k3d/minikube), not a managed cloud cluster. Before enabling any hosted registry or CI feature, verify current pricing and limits; obtain explicit human approval if usage could incur a charge.

---

## 2. Technology Stack

| Concern | Choice | Notes |
|---|---|---|
| Language | Java 21 LTS | Records, sealed types, pattern matching |
| Framework | Spring Boot (latest stable line, pinned at Phase 0) | Verify current release before pinning |
| Cloud | Spring Cloud (release train compatible with chosen Boot) | Gateway only where appropriate |
| Security | Spring Security, OAuth2 Resource Server (JWT), OAuth2 client credentials for service identity | Asymmetric JWT signing |
| Persistence | Spring Data JPA / Hibernate, PostgreSQL 16+ | Flyway migrations |
| Cache / rate limit | Valkey 9.x (Redis-protocol compatible; accessed via Spring Data Redis/Lettuce) — ADR-0001. | Never the sole store for security-critical state (§9.3) |
| Messaging | RabbitMQ 4.x (≥ 4.3), Spring AMQP | Quorum queues everywhere, declared centrally; broker-managed delayed retry and at-least-once dead-lettering (§7.4, §7.5) |
| Resilience | Resilience4j | Timeouts, circuit breakers, bounded retries for sync calls |
| Build | Maven (wrapper), multi-module | Internal BOM |
| Testing | JUnit 5, Mockito, AssertJ, Awaitility, Testcontainers, REST Assured | |
| API docs | springdoc-openapi (OpenAPI 3) | Swagger UI per service + aggregated at gateway |
| Observability | OpenTelemetry (Java agent or Micrometer Tracing bridge — decide by ADR), OTel Collector, Prometheus, Grafana, Jaeger | All OSS |
| Containers | Docker, Docker Compose (profiles) | |
| Orchestration | Kubernetes (kind/k3d/minikube) + Helm | Phase 10, local cluster only |
| CI/CD | GitHub Actions | Free tier |

Exact versions are pinned once in `platform/platform-bom` during Phase 0 and recorded in ADR-0001.

---

## 3. Architecture Overview

```mermaid
flowchart LR
    Client([Client / Swagger UI]) --> GW[API Gateway<br/>JWT validation, rate limit,<br/>routing, correlation ID]
    GW --> ID[Identity Service<br/>users + service clients]
    GW --> CAT[Catalog Service]
    GW --> INV[Inventory Service]
    GW --> ORD[Order Service<br/>Saga Orchestrator]
    GW --> PAY[Payment Service]
    GW --> NOT[Notification Service]

    ORD -- "REST /internal (service token)" --> CAT
    ORD -- "REST /internal reconciliation (service token)" --> INV
    ORD -- "REST /internal reconciliation (service token)" --> PAY

    ORD <-- commands/replies --> MQ[(RabbitMQ)]
    INV <-- commands/replies --> MQ
    PAY <-- commands/replies --> MQ
    MQ -- domain events --> NOT
    CAT -- product events --> MQ
    MQ -- product events --> INV

    ID --- DBID[(identity_db)]
    CAT --- DBC[(catalog_db)]
    INV --- DBI[(inventory_db)]
    ORD --- DBO[(order_db)]
    PAY --- DBP[(payment_db)]
    NOT --- DBN[(notification_db)]
    GW --- R[(Redis)]
    CAT --- R
    ID --- R
```

### 3.1 Communication Principles

- **Synchronous REST** for client-facing queries and commands, and for a small number of read-only service-to-service lookups where the caller needs an immediate answer (Order → Catalog price snapshot; Order → Inventory/Payment status queries during reconciliation). Every sync call is authenticated with a service token (§9.2), has a timeout, bounded retries for idempotent reads only, and a circuit breaker.
- **Asynchronous messaging** (RabbitMQ) for all state-changing cross-service interactions: saga commands, replies, and domain events. Every saga command carries a monotonic per-order `sagaGeneration`; Inventory and Payment reject stale generations, and ownership transfers fence both participants before compensation or successor business commands.
- **No distributed transactions (2PC/XA).** Consistency across services is eventual and achieved via the saga.
- **Database per service.** Locally, one PostgreSQL *instance* hosts six separate *databases*, each with its own owner role that cannot access the others. This preserves ownership while saving memory; in Kubernetes they may be split.

### 3.2 Service Ports (local)

| Service | Port | Database |
|---|---|---|
| api-gateway | 8080 | — (Redis) |
| identity-service | 8081 | identity_db (+ Redis for IP throttling) |
| catalog-service | 8082 | catalog_db (+ Redis cache) |
| inventory-service | 8083 | inventory_db |
| order-service | 8084 | order_db |
| payment-service | 8085 | payment_db |
| notification-service | 8086 | notification_db |
| PostgreSQL / Redis / RabbitMQ | 5432 / 6379 / 5672 (UI 15672) | |
| Prometheus / Grafana / Jaeger / OTel Collector | 9090 / 3000 / 16686 / 4317-4318 | |
| Mailpit (optional SMTP catcher) | 1025 / UI 8025 | |

---

## 4. Service Specifications

### 4.1 API Gateway

**Responsibility:** single entry point; routing, edge authentication, rate limiting, correlation IDs, CORS, request size limits, aggregated OpenAPI.

- Spring Cloud Gateway. Validates JWT signature/expiry/issuer/audience using Identity's JWKS endpoint (cached); rejects invalid tokens with 401 before routing.
- Generates `X-Correlation-Id` if absent; propagates it and W3C `traceparent` downstream.
- **API rate limiting** (token bucket) backed by Redis: per authenticated user, falling back to client IP for anonymous routes. Stricter limits on `/api/v1/auth/**`. Returns `429` with `Retry-After`. Redis-outage behaviour is defined in §9.3.
- Strips client-supplied internal headers (e.g., `X-User-Id`) to prevent spoofing.
- Never routes `/internal/**` paths.
- Gateway is **not** the only security layer: downstream services also validate JWTs (defense in depth).

### 4.2 Identity & Authentication Service

**Responsibility:** user registration, credential verification, user and service token issuance, roles, brute-force protection.

- Entities: `User(id, email[unique, normalized], passwordHash, status, failedLoginCount, lockedUntil, createdAt, version)`, `Role`, `UserRole`, `RefreshToken(id, userId, tokenHash, expiresAt, revokedAt, replacedBy)`, `ServiceClient(clientId, secretHash, allowedScopes, allowedAudiences, enabled)`, `LoginAttempt` (append-only audit).
- Endpoints:
  - `POST /api/v1/auth/register` — creates `CUSTOMER`; generic response to avoid account enumeration.
  - `POST /api/v1/auth/login` — returns short-lived access token (≈15 min) + refresh token (≈7 days).
  - `POST /api/v1/auth/refresh` — **rotating refresh tokens** with reuse detection (reuse revokes the family).
  - `POST /api/v1/auth/logout` — revokes refresh token.
  - `POST /oauth2/token` — OAuth2 **client credentials** grant for service identities (§9.2). Not routed by the gateway.
  - `GET /api/v1/users/me`; `GET/PATCH /api/v1/admin/users/{id}/roles` (ADMIN).
  - `GET /.well-known/jwks.json` — public keys for verification; supports key rotation via `kid`.
- Roles: `CUSTOMER`, `ADMIN` (users); `SERVICE` (service clients only — can never be assigned to a user).
- Passwords: BCrypt (cost ≥ 10) or Argon2id; password policy (min length 12, max 128, deny a common-passwords list).
- Brute-force protection: account lockout persisted in PostgreSQL plus IP throttling in Redis — see §9.3.
- Implementation of the token endpoints (Spring Authorization Server vs minimal custom endpoints) is decided by ADR in Phase 1.

### 4.3 Product Catalog Service

**Responsibility:** product master data and pricing.

- Entities: `Product(id, sku[unique], name, description, price, currency, status[DRAFT|ACTIVE|ARCHIVED], createdAt, updatedAt, version)`, `Category`.
- Endpoints: public `GET /api/v1/products` (paged, filtered, sorted with whitelisted fields; max page size 100), `GET /api/v1/products/{id}`; ADMIN `POST/PUT/PATCH/DELETE(archive)`.
- **Redis cache** (cache-aside) for product-by-id and first pages of listings; TTL + explicit eviction on update; cache failure degrades to DB reads, never to errors.
- Publishes `ProductCreated`, `ProductUpdated`, `ProductArchived` via outbox.
- Internal `GET /internal/v1/products:batch?ids=...` — requires service token with scope `catalog.products.read` (§9.2); used by Order to snapshot name/price at order time.

### 4.4 Inventory Service

**Responsibility:** stock levels, reservations with leases, per-order generation fencing, and the **no-oversell guarantee**.

- Entities:
  - `StockItem(sku PK, onHand, reserved, version, updatedAt)` with DB constraints `onHand >= 0`, `reserved >= 0`, `reserved <= onHand`.
  - `OrderFence(orderId PK, acceptedSagaGeneration, lastControlOperationId, updatedAt, version)` — durable per-order command epoch, including tombstones for orders with no reservation.
  - `Reservation(id, orderId[unique], status, leaseExpiresAt, acceptedSagaGeneration, createdAt, updatedAt, version)`, `ReservationLine(reservationId, sku, quantity)`. Unique `orderId` makes a second reservation for the same order impossible.
  - `StockMovement` (append-only audit ledger).
  - `ParticipantOperationReceipt` (append-only, immutable command receipt keyed by the stable operation identity; stores `orderId`, `sagaGeneration`, `sagaId`, `step`, `operationKey`, command type, definitive outcome, resulting reservation state, participant version, and completion time). It is committed atomically with the stock/reservation effect and reply outbox row.
- Reservation lifecycle: see §5.4.
- Reservation algorithm (all lines of one order in **one local transaction**, all-or-nothing):
  1. Lock the per-order `OrderFence` row (it must already exist; only `FenceOrder` may create it) and require `command.sagaGeneration = acceptedSagaGeneration`; a missing row or stale/future generation is rejected before looking up or mutating reservation state.
  2. If a reservation for `orderId` exists at this generation, re-emit its recorded outcome (idempotency, §6.3) and stop.
  3. Sort lines by SKU (consistent lock ordering → no deadlocks).
  4. Lock all required `stock_item` rows in deterministic SKU order (`SELECT ... FOR UPDATE`). Verify that every SKU exists and `on_hand - reserved >= requested quantity`. If any line is insufficient, make **no stock mutations**; insert a `FAILED` `Reservation` row keyed by `orderId` (including attempted lines and per-SKU failure reasons) and its outbox reply in the same transaction. Do not roll back the failure record.
  5. If every line is available, update all locked rows (`reserved = reserved + quantity`, increment `version`), then insert the `RESERVED` reservation + lines + outbox reply in the same transaction. Any unexpected database error rolls back all stock and reservation changes.
- `CommitInventory`: allowed only when reservation is `RESERVED` → `onHand -= q, reserved -= q`, status `COMMITTED`. Otherwise reply `InventoryCommitFailed` with reason `RESERVATION_EXPIRED | RESERVATION_RELEASED | RESERVATION_NOT_FOUND`.
- `ReleaseInventory`: `RESERVED` → `RELEASED` (`reserved -= q`). Already `RELEASED`/`EXPIRED`/`FAILED`/`RESTOCKED` → success no-op. Never applies to `COMMITTED` (that requires `RestockInventory`). **Unknown `orderId` → inserts a `RELEASED` tombstone** so a late `ReserveInventory` for that order is refused (`InventoryReservationFailed`, reason `ORDER_RELEASED`).
- `RestockInventory` (compensation for a committed reservation): `COMMITTED` → `RESTOCKED` (`onHand += q`). Already `RESTOCKED` → success no-op.
- **Lease expiry sweeper:** scheduled job moves `RESERVED` reservations whose `leaseExpiresAt` is past (database time, §6.7.1) to `EXPIRED` (`reserved -= q`) in `FOR UPDATE SKIP LOCKED` batches and emits `InventoryReservationExpired`. Commit and sweeper serialize on the reservation row lock; whichever commits first wins and the other observes the new status.
- ADMIN endpoints: `GET /api/v1/inventory/{sku}`, `POST /api/v1/inventory/{sku}/adjustments` (restock/correction with reason, `Idempotency-Key`).
- Internal `GET /internal/v1/reservations?orderId=` — scope `inventory.reservations.read`; returns reservation state, accepted generation, and participant version; used by Order reconciliation. Inventory also consumes authenticated `FenceOrder` commands and emits `OrderFenced`/`OrderFenceRejected`.
- Consumes `ProductCreated` → creates `StockItem` with zero stock (idempotent).

### 4.5 Order Management Service (Saga Orchestrator)

**Responsibility:** order lifecycle; orchestration of the `PLACEMENT`, `CANCELLATION`, and `REFUND` sagas; reconciliation.

- Entities: `Order(id, customerId, status, totalAmount, currency, sagaGeneration, createdAt, updatedAt, version)` (`sagaGeneration` is monotonically increasing per order), `OrderLine(orderId, productId, sku, nameSnapshot, unitPriceSnapshot, quantity)`, `SagaInstance`, `SagaStep`, `ReconciliationCase` (persistent saga intent and reconciliation model, §6.2.3), `IdempotencyRecord`.
- Endpoints:
  - `POST /api/v1/orders` — **requires `Idempotency-Key`**; validates lines (1–50 lines, quantity 1–100), first performs a read-only idempotency lookup and returns the stored response if the key already exists; otherwise obtains a Catalog price/name snapshot **outside** the Order database transaction, then rechecks/claims the idempotency key in the write transaction and persists order `PENDING` with `sagaGeneration = 1` + initial `order_generation_event(0 → 1)` + generation-1 `PLACEMENT` saga at `FENCE_PARTICIPANTS` + `FenceOrder` commands to both participants **in one local transaction**; returns `202 Accepted` with `Location`. No network call is made inside a database transaction. If a price changes between the Catalog read and Order commit, the accepted snapshot is the one returned by the completed Catalog read; the response and persisted order use that same snapshot.
  - `GET /api/v1/orders/{id}` (owner or ADMIN; others get 404 to avoid enumeration), `GET /api/v1/orders` (own orders, paged).
  - `POST /api/v1/orders/{id}/cancel` — customer cancel (atomic handoff to `CANCELLATION`, §6.2.6), allowed only in `PENDING` or `INVENTORY_RESERVED` with a `RUNNING` `PLACEMENT` saga and no unresolved reconciliation case; returns `202` if a `CANCELLATION` saga is already active (idempotent, F31); otherwise `409 Conflict`.
  - `POST /api/v1/admin/orders/{id}/refund` — ADMIN, `Idempotency-Key`, allowed only in `CONFIRMED` with no active saga; starts a `REFUND` saga (§6.9).
  - `GET /api/v1/admin/reconciliation-cases?status=OPEN&requiresOperator=` — ADMIN work queue of reconciliation cases (§6.8).
  - `POST /api/v1/admin/reconciliation-cases/{caseId}/actions` — ADMIN operator actions `RETRY`, `RETRY_REFUND`, `HANDOFF_TO_CANCELLATION`, `QUARANTINE_SAGA`, `ASSIGN_INTENT`, `CLOSE` (§6.8.5, §6.8.8).
  - Order responses include `reconciliationRequired` (true while an unresolved case exists); order state, saga status, and case status are reported as separate fields (§6.2.1).
- See §5.2 (order state machine and invariants) and §6 (sagas, reconciliation).

### 4.6 Payment Simulation Service

**Responsibility:** deterministic, configurable payment simulation with a realistic authorize/capture/void/refund lifecycle and per-order generation fencing.

- Entities: `PaymentOrderFence(orderId PK, acceptedSagaGeneration, lastControlOperationId, updatedAt, version)` — durable per-order command epoch, including tombstones when no payment exists; `Payment(id, orderId[unique], amount, currency, status, failureReason, authorizationExpiresAt, acceptedSagaGeneration, createdAt, updatedAt, version)`, `PaymentOperation(id, paymentId, type, refundAttemptId[nullable, unique per payment], sagaGeneration, outcome, createdAt)` (audit trail); and an immutable `ParticipantOperationReceipt` keyed by the stable operation identity, storing `orderId`, `sagaGeneration`, `sagaId`, `step`, `operationKey`, command type, definitive outcome, resulting payment state, participant version, and completion time.
- Payment lifecycle: see §5.3. Every payment command handler locks an existing `PaymentOrderFence` row (created only by `FenceOrder`) and requires the command generation to match; a missing row or mismatched generation is rejected before any payment lookup or mutation.
- Commands are idempotent by `(orderId, sagaGeneration, command type, operation key)` (§6.3): `AuthorizePayment`, `CapturePayment`, `VoidPayment`, `RefundPayment`; refund attempts additionally use `refundAttemptId`.
- Ordering protection: `VoidPayment` for an unknown `orderId` inserts a `VOIDED` tombstone, so a late `AuthorizePayment` for that order is declined with reason `ORDER_VOIDED`. `CapturePayment` on a `VOIDED`/`EXPIRED` payment fails permanently. `VoidPayment` on a `CAPTURED` payment is rejected with `ALREADY_CAPTURED` (the orchestrator then refunds).
- Simulation rules (configurable, deterministic for tests):
  - Amount above a configurable limit → `DECLINED (LIMIT_EXCEEDED)`.
  - Test triggers (magic amounts or customer flags) → `DECLINED (INSUFFICIENT_FUNDS)`, permanent capture failure, permanent refund failure.
  - Configurable artificial latency and transient-failure injection (exception before commit) to exercise retries/timeouts; deterministic via seeded randomness in tests.
  - Authorization validity window `dcp.payment.authorization-ttl` (default 7 days; shortened in tests). An authorization past its window becomes `EXPIRED`.
- ADMIN `GET /api/v1/payments?orderId=`. Internal `GET /internal/v1/payments?orderId=` — scope `payment.payments.read`; returns payment state, accepted generation, and participant version; used by Order reconciliation. Payment also consumes authenticated `FenceOrder` commands and emits `OrderFenced`/`OrderFenceRejected`.

### 4.7 Notification Service

**Responsibility:** user-facing and operator notifications derived from domain events.

- Consumes `OrderConfirmed`, `OrderRejected`, `OrderCancelled`, `OrderRefunded`, `OrderReconciliationRequired` (operator notification), `UserRegistered`.
- Persists `Notification(id, userId, type, channel, status[PENDING|SENT|FAILED], payload, sourceEventId[unique], attempts, createdAt)`.
- Delivery is simulated (structured log) or via local SMTP catcher (Mailpit) behind a profile.
- Idempotent per `sourceEventId`; failed sends retried with backoff then parked in DLQ.
- `GET /api/v1/notifications` (own notifications).

---

## 5. Domain Model Rules

### 5.1 Data Conventions

- Primary keys: application-generated UUIDs (UUIDv7 preferred).
- Every mutable aggregate has `version` (optimistic locking) and `created_at`/`updated_at` (UTC, `timestamptz`).
- Time: database time is authoritative for every persisted deadline, lease, and expiry; the injected `Clock` is used only for in-process logic (§6.7.1).
- Money: `numeric(19,4)` + `char(3)` currency; `BigDecimal` in Java.
- No cross-database foreign keys; references to other services' entities are plain IDs plus snapshots where history matters (e.g., price at order time).
- All state machines are implemented in the domain model; invalid transitions throw and are covered by unit tests.

### 5.2 Order State Machine and Ownership

Three distinct state concepts exist and are never merged (§6.2.1): **order state** (the business lifecycle, this section), **saga status** (whether a workflow is executing, paused, or finished), and **reconciliation-case status** (why automatic progress stopped and who resolves it). Reconciliation is **not** an order state: when a saga is paused for reconciliation, the order keeps its current state and the API exposes `reconciliationRequired: true`.

```mermaid
stateDiagram-v2
    [*] --> PENDING : order created with PLACEMENT saga
    PENDING --> INVENTORY_RESERVED : InventoryReserved / AuthorizePayment
    PENDING --> REJECTED : InventoryReservationFailed
    INVENTORY_RESERVED --> PAYMENT_AUTHORIZED : PaymentAuthorized / CommitInventory
    PAYMENT_AUTHORIZED --> INVENTORY_COMMITTED : InventoryCommitted / CapturePayment
    INVENTORY_COMMITTED --> CONFIRMED : PaymentCaptured
    PENDING --> CANCELLING : handoff PLACEMENT to CANCELLATION
    INVENTORY_RESERVED --> CANCELLING : handoff PLACEMENT to CANCELLATION
    PAYMENT_AUTHORIZED --> CANCELLING : handoff PLACEMENT to CANCELLATION
    INVENTORY_COMMITTED --> CANCELLING : handoff PLACEMENT to CANCELLATION
    CANCELLING --> CANCELLED : all compensations verified
    CONFIRMED --> REFUND_PENDING : refund succession, REFUND saga created
    REFUND_PENDING --> REFUNDED : refund and restock verified
    REJECTED --> [*]
    CANCELLED --> [*]
    REFUNDED --> [*]
```

No other order transitions exist. In particular nothing leads from `CANCELLING`, `CANCELLED`, `REFUND_PENDING`, `REFUNDED`, or `REJECTED` to `CONFIRMED`, and nothing leads back into a `PLACEMENT`-owned state.

#### 5.2.1 Order-State Ownership Matrix

Every order state has **exactly one owning saga type**, including terminal states. An order transition is executed only (a) by the active saga whose type owns the source state, or (b) by one of the two ownership-transfer transitions in §5.2.2. "In flight" means a reply has been produced but not yet processed.

| Order state | Owning saga type | Entered via | Leaves via | Final? | Permitted payment states | Permitted reservation states |
|---|---|---|---|---|---|---|
| `PENDING` | `PLACEMENT` | Order creation (same transaction creates the `PLACEMENT` saga) | `INVENTORY_RESERVED`, `REJECTED` (placement); `CANCELLING` (handoff) | No | none | none; `RESERVED`/`FAILED` in flight |
| `INVENTORY_RESERVED` | `PLACEMENT` | `InventoryReserved` | `PAYMENT_AUTHORIZED` (placement); `CANCELLING` (handoff) | No | none; `AUTHORIZED`/`DECLINED` in flight | `RESERVED`; `EXPIRED` if the lease was stressed (§6.5) |
| `PAYMENT_AUTHORIZED` | `PLACEMENT` | `PaymentAuthorized` | `INVENTORY_COMMITTED` (placement); `CANCELLING` (handoff) | No | `AUTHORIZED` | `RESERVED`; `COMMITTED` in flight; `EXPIRED` if stressed |
| `INVENTORY_COMMITTED` | `PLACEMENT` | `InventoryCommitted` | `CONFIRMED` (placement); `CANCELLING` (handoff) | No | `AUTHORIZED`; `CAPTURED` in flight; `EXPIRED` (capture will fail) | `COMMITTED` |
| `CONFIRMED` | `PLACEMENT` | `PaymentCaptured`, or reconciliation cell `PC×RC` (§6.8.4) | `REFUND_PENDING` (refund succession only) | Final unless refunded | `CAPTURED` | `COMMITTED` |
| `REJECTED` | `PLACEMENT` | `InventoryReservationFailed` | — | Yes | none | `FAILED`, none |
| `CANCELLING` | `CANCELLATION` | Handoff | `CANCELLED` | No | any (being driven to the `CANCELLED` set) | any (being driven to the `CANCELLED` set) |
| `CANCELLED` | `CANCELLATION` | All compensations verified | — | Yes | none, `DECLINED`, `VOIDED`, `EXPIRED`, `REFUNDED` | none, `FAILED`, `RELEASED`, `EXPIRED`, `RESTOCKED` |
| `REFUND_PENDING` | `REFUND` | Refund succession | `REFUNDED` | No | `CAPTURED`, `REFUND_PENDING`; `REFUND_FAILED` only with a case in `AWAITING_OPERATOR`; `REFUNDED` in flight | `COMMITTED`, `RESTOCKED` |
| `REFUNDED` | `REFUND` | Refund and restock verified | — | Yes | `REFUNDED` | `RESTOCKED` |

Owned-state sets: `PLACEMENT` = {`PENDING`, `INVENTORY_RESERVED`, `PAYMENT_AUTHORIZED`, `INVENTORY_COMMITTED`, `CONFIRMED`, `REJECTED`}; `CANCELLATION` = {`CANCELLING`, `CANCELLED`}; `REFUND` = {`REFUND_PENDING`, `REFUNDED`}. The sets are disjoint and cover all ten states.

#### 5.2.2 Ownership-Transfer Transitions

There are exactly two ownership-transfer categories: placement handoff to cancellation (with normal and quarantine-assignment variants) and confirmed-order refund succession. Each is a single local transaction (§6.2.6).

| Transfer | From state (owner, saga status) | To state (owner) | Preconditions | Atomic effects |
|---|---|---|---|---|
| **Normal handoff** | `PENDING`, `INVENTORY_RESERVED`, `PAYMENT_AUTHORIZED`, `INVENTORY_COMMITTED` (`PLACEMENT`, `RUNNING` or `SUSPENDED`) | `CANCELLING` (`CANCELLATION`) | Valid handoff trigger; no unresolved `COMMIT_INVENTORY`/`CAPTURE_PAYMENT` outcome unless participant fencing can first establish its result; all relevant command outcomes are reconciled after fencing | `PLACEMENT` → `HANDED_OFF`; its case (if any) → `RESOLVED(HANDOFF)`; increment order generation; insert `CANCELLATION` at `FENCE_PARTICIPANTS`; emit only `FenceOrder` commands; after both fence acknowledgements, derive and emit compensations |
| **Quarantine assignment** | Same four non-final placement-owned states (`PLACEMENT` is `QUARANTINED`) | `CANCELLING` (`CANCELLATION`) | `INTENT_UNAVAILABLE`; audited `QUARANTINE_SAGA` completed; fresh participant fence and snapshots required; unknown outcomes are not guessed | Keep predecessor `QUARANTINED`; increment order generation; insert `CANCELLATION` at `FENCE_PARTICIPANTS`; emit only `FenceOrder`; after both acknowledgements, derive compensation from authoritative snapshots |
| **Refund succession** | `CONFIRMED` (`PLACEMENT`, `COMPLETED`; or `QUARANTINED` with a `CLOSE` proving I1, §6.8.8) | `REFUND_PENDING` (`REFUND`) | ADMIN request with `Idempotency-Key`; no active saga; no unresolved case | Increment generation; insert `REFUND` at `FENCE_PARTICIPANTS`; order → `REFUND_PENDING`; emit only `FenceOrder` commands. After both acknowledgements, issue `RefundPayment` + `RestockInventory` |

Handoff triggers (stored as the `CANCELLATION` saga's immutable `trigger`):

| Order state at handoff | Valid triggers |
|---|---|
| `PENDING` | `CUSTOMER_CANCEL`, `PRE_COMMIT_DEADLINE`, `RESERVE_ATTEMPTS_EXHAUSTED`, `RESERVATION_EXPIRED`, `RECONCILIATION_DECISION`, `OPERATOR_HANDOFF` |
| `INVENTORY_RESERVED` | `PAYMENT_DECLINED`, `CUSTOMER_CANCEL`, `PRE_COMMIT_DEADLINE`, `AUTHORIZE_ATTEMPTS_EXHAUSTED`, `RESERVATION_EXPIRED`, `RECONCILIATION_DECISION`, `OPERATOR_HANDOFF` |
| `PAYMENT_AUTHORIZED` | `COMMIT_FAILED`, `INSUFFICIENT_LEASE`, `RECONCILIATION_DECISION`, `OPERATOR_HANDOFF` |
| `INVENTORY_COMMITTED` | `CAPTURE_FAILED`, `RECONCILIATION_DECISION`, `OPERATOR_HANDOFF` |

`OPERATOR_ASSIGNED` is valid from any of the four non-final placement-owned states only after the `PLACEMENT` saga is `QUARANTINED` (§6.8.8). The quarantined predecessor remains `QUARANTINED`; this is an audited assignment, not a normal `HANDED_OFF` transition. Both paths increment the order generation and fence both participants before any compensation.

#### 5.2.3 Final-State Semantics

| Final order state | Business meaning | Reached by | Payment permitted | Formal rule |
|---|---|---|---|---|
| `CONFIRMED` | Fulfilled: paid and stock allocated | `PLACEMENT` (K1 or cell L20) | `CAPTURED` only | I1 |
| `REJECTED` | Never accepted: stock unavailable; no payment ever requested | `PLACEMENT` | none only | I3 |
| `CANCELLED` | **Never fulfilled.** Every hold is released; funds captured before cancellation have been **refunded** | `CANCELLATION` (K2) | none, `DECLINED`, `VOIDED`, `EXPIRED`, `REFUNDED` | I2 |
| `REFUNDED` | **Fulfilled, then reversed** by an admin refund of a `CONFIRMED` order | `REFUND` (K3) | `REFUNDED` only | I4 |

Permitted reservation states are given in §5.2.1 and I1–I4.

Rules:
- Cancellation after capture ends in `CANCELLED` with payment `REFUNDED`. The order stays `CANCELLING` until `PaymentRefunded` is processed; it never becomes `CANCELLED` while payment is `CAPTURED`, `REFUND_PENDING`, or `REFUND_FAILED`.
- `REFUNDED` is reserved for orders that were `CONFIRMED`. A cancelled order never becomes `REFUNDED`; a confirmed order never becomes `CANCELLED`.
- `REFUND_FAILED` can exist only on an order in `CANCELLING` or `REFUND_PENDING` whose case is `AWAITING_OPERATOR`; the order cannot reach a final state until the payment is `REFUNDED`.

#### 5.2.4 Invariants

| ID | Invariant |
|---|---|
| I1 | `CONFIRMED` ⇒ payment `CAPTURED` ∧ reservation `COMMITTED`. |
| I2 | `CANCELLED` ⇒ payment ∈ {none, `DECLINED`, `VOIDED`, `EXPIRED`, `REFUNDED`} ∧ reservation ∈ {none, `FAILED`, `RELEASED`, `EXPIRED`, `RESTOCKED`}. |
| I3 | `REJECTED` ⇒ payment none ∧ reservation ∈ {none, `FAILED`}. |
| I4 | `REFUNDED` ⇒ payment `REFUNDED` ∧ reservation `RESTOCKED`. |
| I5 | A payment in `CAPTURED`, `REFUND_PENDING`, or `REFUND_FAILED` on an order that is not `CONFIRMED` exists only while the order is `INVENTORY_COMMITTED` (capture reply in flight), `CANCELLING`, or `REFUND_PENDING`, or while an unresolved case (always alerted) covers the order. |
| I6 | **Single controller:** at most one active saga (`RUNNING` or `SUSPENDED`; a status that cannot be read or interpreted counts as active, §6.8.8) per order. An order transition is executed only by the active saga that owns the source state, or by an ownership-transfer transition (§5.2.2). |
| I7 | **Intent preservation:** a saga never moves an order outside its owned-state set except through §5.2.2; `CANCELLATION` and `REFUND` sagas never yield `CONFIRMED`; saga succession is limited to §6.2.2. |
| I8 | **Concept linkage:** a saga is `SUSPENDED` ⇔ exactly one unresolved case references it; at most one unresolved case per order; an unresolved case references a `SUSPENDED` saga, except `INTENT_UNAVAILABLE` (the suspect saga, `SUSPENDED` or `QUARANTINED`, or none if unidentifiable) and `INVARIANT_VIOLATION` (the order's last `COMPLETED` saga). Opening or claiming a case never changes order state or step state. |
| I9 | **Generation fencing:** every participant's accepted generation equals the order's current command generation before any business command is issued; participant commands with lower generations are rejected; only an authenticated, exact-next-generation `FenceOrder` can advance a participant; every ownership transfer, repair, and fence-only case closure increments the order generation exactly once and fences both participants before business actions or case closure. |

### 5.3 Payment State Machine

```mermaid
stateDiagram-v2
    [*] --> AUTHORIZED : AuthorizePayment (approved)
    [*] --> DECLINED : AuthorizePayment (declined)
    [*] --> VOIDED : VoidPayment for unknown order (tombstone)
    AUTHORIZED --> CAPTURED : CapturePayment
    AUTHORIZED --> VOIDED : VoidPayment
    AUTHORIZED --> EXPIRED : authorization TTL elapsed
    CAPTURED --> REFUND_PENDING : RefundPayment accepted
    REFUND_PENDING --> REFUNDED : refund completed
    REFUND_PENDING --> REFUND_FAILED : refund failed permanently
    REFUND_FAILED --> REFUND_PENDING : operator RETRY_REFUND
    DECLINED --> [*]
    VOIDED --> [*]
    EXPIRED --> [*]
    REFUNDED --> [*]
```

| Payment state | Funds held? | Final? |
|---|---|---|
| none | No | — |
| `DECLINED` / `VOIDED` / `EXPIRED` | No | Yes |
| `AUTHORIZED` | Authorization hold | No |
| `CAPTURED` | Taken | No |
| `REFUND_PENDING` | Being returned | No |
| `REFUND_FAILED` | Taken; return failed | No |
| `REFUNDED` | Returned | Yes |

The order states in which each payment state may occur are defined once, in the ownership matrix (§5.2.1). Every payment operation is tagged with the generation that authorized it. A refund retry after a definitive `REFUND_FAILED` creates a new `refundAttemptId`; duplicate delivery of the same attempt never creates a second refund. A `REFUND_PENDING` operation is durable and is resumed/re-observed rather than replaced by another attempt.

### 5.4 Reservation State Machine

```mermaid
stateDiagram-v2
    [*] --> RESERVED : ReserveInventory (stock available)
    [*] --> FAILED : ReserveInventory (insufficient stock)
    [*] --> RELEASED : ReleaseInventory for unknown order (tombstone)
    RESERVED --> COMMITTED : CommitInventory
    RESERVED --> RELEASED : ReleaseInventory
    RESERVED --> EXPIRED : lease elapsed (sweeper)
    COMMITTED --> RESTOCKED : RestockInventory
    FAILED --> [*]
    RELEASED --> [*]
    EXPIRED --> [*]
    RESTOCKED --> [*]
```

---

## 6. Sagas (Orchestration)

### 6.1 Principles

1. **Orchestrated by the Order service**, which persists every saga, its steps, and every reconciliation case (§6.2). Participants (Inventory, Payment) never talk to each other.
2. **One local transaction per transition:** update order + saga + steps and write the next command(s) to the outbox atomically. **No network call inside a DB transaction** — reconciliation queries participants outside any transaction (§6.8.2).
3. **Per-order serialization:** every transaction that changes order state, saga status, saga steps, or case status first locks the order row (`SELECT … FOR UPDATE`), then touches saga, step, and case rows in that fixed order (no deadlocks). Participant command handlers and `FenceOrder` handlers serialize on the participant's per-order fence row in one local transaction.
4. **Sequential completion:** `CommitInventory` first, then `CapturePayment`. Funds are captured only after stock is permanently allocated, so the normal failure paths never require a refund.
5. **Replies carry definitive business outcomes only.** Transient errors are retried inside the participant (consumer retry → DLQ, §7.4) and are never replied as failures.
6. **Every saga command is generation-fenced and idempotent** by `(orderId, sagaGeneration, command type, operation key)` in addition to message-level dedup (§8.2), and carries `sagaId` + `step` + `sagaGeneration`, echoed in replies. A participant rejects a command whose generation is lower than its accepted generation; a command cannot advance the generation—only the authenticated `FenceOrder` protocol can do so.
7. **Uncertainty rule:**
   - *Before `CommitInventory` is issued*, compensations (`ReleaseInventory`, `VoidPayment`) are safe even when a forward step's outcome is unknown, because they are idempotent and tombstone unknown orders. The `PLACEMENT` saga may hand off after its retry budget.
   - *From `CommitInventory` onwards*, no saga compensates on an unknown outcome. It first learns the outcome (re-issue, then status query) and only then completes or hands off.
8. **Intent is persisted, never reconstructed:** each saga stores its type, trigger, target outcome, current step, and per-step progress (§6.2.3). Participant states are used only to decide *how* to reach the persisted target, never *which* target to pursue.
9. **Generation fencing at every ownership change:** each order has a monotonic `sagaGeneration`. The initial `PLACEMENT` saga uses generation 1. Every successor or repair saga increments it exactly once. Before a successor issues any business command, it sends `FenceOrder` to both Inventory and Payment and waits for both authoritative acknowledgements. Participant commands from older generations are rejected, including delayed commands already in the broker.
10. **No silent stuck orders:** every running saga has deadlines. When automatic recovery is exhausted the saga becomes `SUSPENDED`, a reconciliation case is opened, `OrderReconciliationRequired` is emitted, and an alert fires.

### 6.2 Saga Model

#### 6.2.1 Three Distinct State Concepts

| Concept | Stored in | Values | Question it answers | Changed only by |
|---|---|---|---|---|
| **Order state** | `orders.status` | 10 states (§5.2.1) | Where is the customer's order in its business lifecycle? | The owning active saga, or an ownership transfer (§5.2.2) |
| **Saga status** (+ `current_step`, `saga_step`) | `saga_instance.status` | `RUNNING`, `SUSPENDED`, `COMPLETED`, `HANDED_OFF`, `QUARANTINED` | Is a workflow executing, paused for reconciliation, finished, handed off, or set aside as corrupted? | Saga engine and reconciliation apply step (§6.2.4) |
| **Reconciliation-case status** | `reconciliation_case.status` | `OPEN`, `CLAIMED`, `AWAITING_OPERATOR`, `RESOLVED` | Why did automatic progress stop, and who is resolving it? | Case opener, reconciliation runs, operator actions (§6.2.4) |

The concepts are linked only through invariants I6 and I8; no column encodes more than one of them.

#### 6.2.2 Saga Types and Succession

| Saga type | Business intent | `target_outcome` (persisted) | Possible `final_outcome` | Started by (`trigger`) | Generation rule |
|---|---|---|---|---|
| `PLACEMENT` | Fulfil the order | `CONFIRMED` | `CONFIRMED`, `REJECTED` (or status `HANDED_OFF`/`QUARANTINED`) | `ORDER_PLACED` | Initial generation 1; fence both participants before business commands |
| `CANCELLATION` | Leave an unfulfilled order holding no funds and no stock | `CANCELLED` | `CANCELLED` | Handoff triggers (§5.2.2), `INVARIANT_REPAIR`, `OPERATOR_ASSIGNED` | Successor generation = current `orders.saga_generation` + 1 (may exceed predecessor saga generation after a fence-only `CLOSE`); fence both participants |
| `REFUND` | Reverse a confirmed order | `REFUNDED` | `REFUNDED` | `ADMIN_REFUND`, `INVARIANT_REPAIR`, `OPERATOR_ASSIGNED` | Successor generation = current `orders.saga_generation` + 1 (may exceed predecessor saga generation after a fence-only `CLOSE`); fence both participants |

Owned order states are defined once, in §5.2.1.

**Allowed succession** (any other combination is rejected by the domain model and a DB check on `(saga_type, trigger, predecessor type)`). Each row that creates a successor increments `orders.saga_generation` by exactly one in the same transaction; the new saga stores that value and starts with `FENCE_PARTICIPANTS`.

| Predecessor (type, status) | Successor | Order state | Order state change |
|---|---|---|---|
| none | `PLACEMENT` (`ORDER_PLACED`) | new | → `PENDING` |
| `PLACEMENT` (`RUNNING`/`SUSPENDED` → `HANDED_OFF`) | `CANCELLATION` (handoff trigger) | `PLACEMENT`-owned, non-final | → `CANCELLING` |
| `PLACEMENT` (`COMPLETED(CONFIRMED)`, or `QUARANTINED` + `CLOSE` proving I1) | `REFUND` (`ADMIN_REFUND`) | `CONFIRMED` | → `REFUND_PENDING` |
| `CANCELLATION` (`COMPLETED`) | `CANCELLATION` (`INVARIANT_REPAIR`) | `CANCELLED` | none (repair never changes order state) |
| `REFUND` (`COMPLETED`) | `REFUND` (`INVARIANT_REPAIR`) | `REFUNDED` | none |
| Any type, `QUARANTINED` (case `INTENT_UNAVAILABLE`) | Per the `ASSIGN_INTENT` table (§6.8.8), trigger `OPERATOR_ASSIGNED` | Per §6.8.8 | `PLACEMENT`-owned non-final → `CANCELLING`; otherwise none |

#### 6.2.3 Persistent Model (Order service database)

`orders.saga_generation` is the authoritative per-order command epoch. `order_generation_event` is append-only, unique on `(order_id, new_generation)`, and stores `(order_id, previous_generation, new_generation, reason, actor, case_id, predecessor_saga_id, successor_saga_id, created_at)`; the initial order transaction records `0 → 1`. It records normal handoffs, refund succession, repairs, quarantine assignments, and fence-only case closures. The generation is incremented and its event is written in the same transaction that creates the saga or begins the fence-only closure.

`saga_instance` — the durable business intent and execution status.

| Column | Purpose | Mutability |
|---|---|---|
| `id`, `order_id` | Identity | Immutable |
| `saga_generation` | Monotonic generation copied from `orders.saga_generation`; unique per order; initial placement = 1 | Immutable |
| `saga_type` | `PLACEMENT` / `CANCELLATION` / `REFUND` | Immutable |
| `trigger` | Why the saga started (values in §5.2.2 and §6.2.2) | Immutable |
| `target_outcome` | `CONFIRMED` / `CANCELLED` / `REFUNDED`; check constraint ties it to `saga_type` | Immutable |
| `predecessor_saga_id` | Handed-off `PLACEMENT`, completed `PLACEMENT` (refund), or completed saga being repaired | Immutable |
| `status` | `RUNNING`, `SUSPENDED`, `COMPLETED`, `HANDED_OFF` (only `PLACEMENT`), `QUARANTINED` | Per §6.2.4 |
| `lease_expires_at` | `PLACEMENT` only: the reservation lease sent in `ReserveInventory` (§6.7) | Immutable |
| `current_step` | Current stage: `FENCE_PARTICIPANTS`, `RESERVE_INVENTORY`, `AUTHORIZE_PAYMENT`, `COMMIT_INVENTORY`, `CAPTURE_PAYMENT`, `COMPENSATE`, `REFUND_AND_RESTOCK`, `DONE` | Advances per §6.2.5 |
| `final_outcome` | Set exactly once when `COMPLETED` (`CONFIRMED`, `REJECTED`, `CANCELLED`, `REFUNDED`) | Write-once |
| `window_deadline_at` | Pre-commit deadline (`PLACEMENT`) or compensation retry window (`CANCELLATION`/`REFUND`) | Reset on resume |
| `started_at`, `ended_at`, `version` | Lifecycle and optimistic locking | — |

Constraints: unique `(order_id, saga_generation)`; partial unique index on `order_id` where `status IN ('RUNNING','SUSPENDED')` (I6); `orders.saga_generation` is non-null, starts at 1, and is the authoritative per-order command epoch. It normally equals the active saga's generation; after a fence-only reconciliation closure (`CLOSE`) it may be greater than the newest saga generation because no business saga is created. Every increment is recorded in append-only `order_generation_event(order_id, previous_generation, new_generation, reason, actor, case_id, predecessor_saga_id, successor_saga_id, created_at)`; `new_generation = previous_generation + 1`. An active business saga must always match the order's current generation. Enforce these relationships in the same order-row-locked transaction and with deferred constraint triggers where practical. check `(saga_type, target_outcome)` ∈ {(`PLACEMENT`,`CONFIRMED`), (`CANCELLATION`,`CANCELLED`), (`REFUND`,`REFUNDED`)}; check `status = 'COMPLETED'` ⇔ `final_outcome IS NOT NULL`; check `status` ∈ the five values; DB trigger rejects updates to immutable columns and any status change out of `COMPLETED`, `HANDED_OFF`, or `QUARANTINED`.

`saga_step` — completed steps, current progress, and retry information. The `FENCE_PARTICIPANTS` stage has two required steps, `FENCE_INVENTORY` and `FENCE_PAYMENT`; no business step may be armed until both are `SUCCEEDED` for the saga's generation.

| Column | Purpose |
|---|---|
| `saga_id`, `step` | Primary key; steps from the catalogue in §6.2.5 |
| `stage` | The `current_step` value this step belongs to |
| `status` | `PENDING`, `IN_FLIGHT`, `SUCCEEDED`, `FAILED`, `NOT_REQUIRED` |
| `attempts`, `max_attempts`, `next_attempt_at`, `step_deadline_at` | Retry information |
| `last_command_id` | `messageId` of the latest command issued for this step | 
| `operation_key` | Stable business operation key for this step; for `REFUND_PAYMENT`, the current `refundAttemptId`; retained across duplicate delivery and changed only for an explicitly authorized new attempt |
| `outcome`, `last_error`, `completed_at` | Definitive reply recorded (e.g., `PaymentVoidRejected(ALREADY_CAPTURED)`) |

`reconciliation_case` — why automatic progress stopped and how it was resolved.

| Column | Purpose |
|---|---|
| `id`, `order_id` | Identity; partial unique index on `order_id` where `status <> 'RESOLVED'` (I8) |
| `saga_id` | Saga being reconciled (`SUSPENDED`), suspect saga (`SUSPENDED` or `QUARANTINED` for `INTENT_UNAVAILABLE`), last `COMPLETED` saga (`INVARIANT_VIOLATION`), or null if unidentifiable (`INTENT_UNAVAILABLE`) |
| `reason` | `OUTCOME_UNRESOLVED`, `RETRY_WINDOW_EXHAUSTED`, `REFUND_FAILED`, `INTENT_UNAVAILABLE`, `INTENT_CONFLICT`, `INVARIANT_VIOLATION`, `AUTO_RESOLUTION_EXHAUSTED` (latest reason; history in audit log) |
| `status` | `OPEN`, `CLAIMED`, `AWAITING_OPERATOR`, `RESOLVED` (§6.2.4) |
| `auto_attempts`, `next_attempt_at` | Reconciliation retry information |
| `claimed_by`, `claim_expires_at` | Run lease (F25, F26) |
| `control_operation_id`, `fence_generation`, `fence_inventory_status`, `fence_payment_status`, `fence_deadline_at`, `fence_attempts` | Durable fence-only `CLOSE` progress; `control_operation_id = case_id`; statuses `PENDING`, `IN_FLIGHT`, `SUCCEEDED`, `FAILED`; null for ordinary cases |
| `last_observation` | JSON snapshot of participant states and versions used for the last decision |
| `resolution`, `resolved_by`, `resolution_note`, `opened_at`, `resolved_at`, `version` | Audit trail; `resolution` ∈ {`COMPLETE`, `RESUME`, `HANDOFF`, `ASSIGN_INTENT`, `CLOSE`} |

Every case transition and operator action is also appended to `reconciliation_case_event` (append-only audit). `order_generation_event` records every command-epoch increment, including fence-only closure. Fence requests, accepted/rejected generations, participant snapshots, and stale-command rejections are likewise retained in participant audit records with `orderId`, optional `sagaId`/`caseId`, generation, command/message IDs, and timestamps.

`saga_quarantine` (append-only): `saga_id`, `order_id`, `case_id`, `raw_saga` (jsonb, all columns as text), `raw_steps` (jsonb), `snapshot_version`, `quarantined_by`, `quarantined_at`, `note` (§6.8.8).

Not stored, to avoid duplicated state: the *previous order state* (reconciliation never changes order state when it starts, so the current state is the pre-reconciliation state) and *completed compensations* as a separate list (they are the `saga_step` rows with status `SUCCEEDED`).

#### 6.2.4 Saga-Status and Case-Status Transitions

**Saga status:**

| From | To | Trigger | Saga types | Effects in the same transaction |
|---|---|---|---|---|
| — | `RUNNING` | Creation (§6.2.2) | All | Steps inserted; first commands to outbox; order change per succession table |
| `RUNNING` | `COMPLETED` | Target (or `REJECTED`) verified | All | `final_outcome` set; order → final state in the owned set (repairs: unchanged); outcome event |
| `RUNNING` | `HANDED_OFF` | Handoff | `PLACEMENT` | §6.2.6 |
| `RUNNING` | `SUSPENDED` | Case opened (§6.8.1) | All | Case inserted `OPEN` or `AWAITING_OPERATOR`; `OrderReconciliationRequired` to outbox; **order unchanged** |
| `SUSPENDED` | `RUNNING` | Case resolved with `RESUME` | All | Outstanding steps re-armed with new deadlines; commands to outbox |
| `SUSPENDED` | `COMPLETED` | Case resolved with `COMPLETE` | All | As `RUNNING → COMPLETED` |
| `SUSPENDED` | `HANDED_OFF` | Case resolved with `HANDOFF` | `PLACEMENT` | §6.2.6 |
| `RUNNING` | `SUSPENDED` | Intent validation or load failure (F28, F34) | All | Status-only SQL update; case `INTENT_UNAVAILABLE` (`AWAITING_OPERATOR`); no command, no step change, **order unchanged** |
| `SUSPENDED` (or any non-final raw status) | `QUARANTINED` | Operator `QUARANTINE_SAGA` | All | Snapshot to `saga_quarantine`; version-checked status update; nothing else (§6.8.8) |

`COMPLETED`, `HANDED_OFF`, and `QUARANTINED` are final. A `SUSPENDED` saga issues no new forward steps; the reconciliation apply step may issue compensations whose outcome does not depend on the pending decision (§6.8.4, cancellation/refund cells marked "+ operator").

**Reconciliation-case status:**

| From | To | Trigger |
|---|---|---|
| — | `OPEN` | Opened with an automatically resolvable reason (`OUTCOME_UNRESOLVED`, `RETRY_WINDOW_EXHAUSTED`) |
| — | `AWAITING_OPERATOR` | Opened with `REFUND_FAILED`, `INTENT_UNAVAILABLE`, `INTENT_CONFLICT`, `INVARIANT_VIOLATION` |
| `OPEN` | `CLAIMED` | Reconciliation job claims (§6.8.2) |
| `AWAITING_OPERATOR` | `CLAIMED` | Operator action claims (§6.8.5) |
| `CLAIMED` (claim expired) | `CLAIMED` | Another run re-claims after a crash (F25) |
| `CLAIMED` | `RESOLVED` | Decision applied (`COMPLETE`, `RESUME`, `HANDOFF`, `ASSIGN_INTENT`, `CLOSE`) |
| `CLAIMED` | `OPEN` | Participant unreachable or version conflict; `auto_attempts += 1`; backoff (budget left) |
| `CLAIMED` | `AWAITING_OPERATOR` | Decision requires an operator, or attempt budget exhausted (`AUTO_RESOLUTION_EXHAUSTED`) |

`RESOLVED` is final. A new problem opens a new case.

#### 6.2.5 Step Catalogue and Step Transitions

Every saga, including initial `PLACEMENT`, starts in `FENCE_PARTICIPANTS`. It issues `FenceOrder` to Inventory and Payment in parallel, each with the saga generation and expected predecessor generation (0 for initial placement). The saga advances to its business stage only after both `OrderFenced` replies prove that each participant has accepted the new generation. A timeout reissues the same fence idempotently; an inconsistent or higher participant generation opens `INTENT_CONFLICT` and requires an operator. A participant accepts a fence only when its currently accepted generation exactly equals `expectedPreviousGeneration`; a duplicate fence for the already accepted `newGeneration` returns the existing result. Any lower-than-expected or higher-than-expected generation is a conflict requiring operator recovery; generations are never skipped.

| Saga | `current_step` | Steps in stage | On success | On definitive failure | On retry budget exhausted |
|---|---|---|---|---|---|
| `PLACEMENT` / `CANCELLATION` / `REFUND` / repair | `FENCE_PARTICIPANTS` | `FENCE_INVENTORY`, `FENCE_PAYMENT` | Both `OrderFenced` acknowledgements verified → initial placement continues to `RESERVE_INVENTORY`; successor/repair derives business steps from participant snapshots and continues to `COMPENSATE` or `REFUND_AND_RESTOCK` | Generation mismatch, participant ahead, or invalid predecessor → case `INTENT_CONFLICT`; no business command | Reconciliation case; never bypass the fence |
| `PLACEMENT` | `RESERVE_INVENTORY` | `RESERVE_INVENTORY` | → `AUTHORIZE_PAYMENT`; order `INVENTORY_RESERVED` | `InventoryReservationFailed` → `COMPLETED(REJECTED)` | Handoff (`RESERVE_ATTEMPTS_EXHAUSTED`) |
| `PLACEMENT` | `AUTHORIZE_PAYMENT` | `AUTHORIZE_PAYMENT` | → `COMMIT_INVENTORY`; order `PAYMENT_AUTHORIZED`; commit issued only if the lease check passes (§6.7.2), otherwise handoff (`INSUFFICIENT_LEASE`) | `PaymentDeclined` → handoff (`PAYMENT_DECLINED`) | Handoff (`AUTHORIZE_ATTEMPTS_EXHAUSTED`) |
| `PLACEMENT` | `COMMIT_INVENTORY` | `COMMIT_INVENTORY` | → `CAPTURE_PAYMENT`; order `INVENTORY_COMMITTED` | `InventoryCommitFailed` → handoff (`COMMIT_FAILED`) | Status query; unresolved → case `OUTCOME_UNRESOLVED` |
| `PLACEMENT` | `CAPTURE_PAYMENT` | `CAPTURE_PAYMENT` | → `DONE`; `COMPLETED(CONFIRMED)`; order `CONFIRMED` | `PaymentCaptureFailed` → handoff (`CAPTURE_FAILED`) | Status query; unresolved → case `OUTCOME_UNRESOLVED` |
| `CANCELLATION` | `COMPENSATE` | Inventory: `RELEASE_INVENTORY` or `RESTOCK_INVENTORY`; payment: `VOID_PAYMENT`, `REFUND_PAYMENT`, or `NOT_REQUIRED` (parallel) | All `SUCCEEDED`/`NOT_REQUIRED` and I2 sets reached → `DONE`; `COMPLETED(CANCELLED)`; order `CANCELLED` | `PaymentVoidRejected(ALREADY_CAPTURED)` → `VOID_PAYMENT` `FAILED`, `REFUND_PAYMENT` added `PENDING`; `PaymentRefundFailed` → case `REFUND_FAILED` | Case `RETRY_WINDOW_EXHAUSTED` |
| `REFUND` | `REFUND_AND_RESTOCK` | `REFUND_PAYMENT`, `RESTOCK_INVENTORY` (parallel) | Both `SUCCEEDED` → `DONE`; `COMPLETED(REFUNDED)`; order `REFUNDED` | `PaymentRefundFailed` → case `REFUND_FAILED` | Case `RETRY_WINDOW_EXHAUSTED` |

Step status transitions: `PENDING → IN_FLIGHT` (command written to outbox, `attempts += 1`); `IN_FLIGHT → IN_FLIGHT` (re-issue at deadline, `attempts += 1`); `IN_FLIGHT → SUCCEEDED | FAILED` (definitive reply for this `sagaId` + `sagaGeneration` + `step`); `PENDING → NOT_REQUIRED` (derivation at creation). `SUCCEEDED`, `FAILED`, and `NOT_REQUIRED` are final for the step.

**Compensation-step derivation** (only after both successor-generation fence acknowledgements; recomputed only by reconciliation):
- Inventory: `COMMIT_INVENTORY` `SUCCEEDED` → `RESTOCK_INVENTORY`; otherwise `RELEASE_INVENTORY` (tombstone-safe even if no reservation exists).
- Payment: `CAPTURE_PAYMENT` `SUCCEEDED` → `REFUND_PAYMENT`; `AUTHORIZE_PAYMENT` ever issued → `VOID_PAYMENT`; never issued → `NOT_REQUIRED`.

#### 6.2.6 Atomic Handoff and Succession

Handoff `PLACEMENT → CANCELLATION`, one Order-service transaction:

```sql
BEGIN;
SELECT status, saga_generation, version
  FROM orders WHERE id = :orderId FOR UPDATE;                         -- serialize per order
-- Validate source state, active PLACEMENT owner, case guard, and known/allowed handoff trigger.
UPDATE saga_instance
   SET status = 'HANDED_OFF', ended_at = now(), version = version + 1
 WHERE id = :placementId AND saga_type = 'PLACEMENT'
   AND status IN ('RUNNING', 'SUSPENDED') AND version = :placementVersion; -- exactly 1 row
UPDATE reconciliation_case
   SET status = 'RESOLVED', resolution = 'HANDOFF',
       resolved_at = now(), version = version + 1
 WHERE saga_id = :placementId AND status <> 'RESOLVED';                -- 0 or 1 row
UPDATE orders
   SET status = 'CANCELLING',
       saga_generation = saga_generation + 1,
       version = version + 1
 WHERE id = :orderId AND status = :expectedPlacementState
 RETURNING saga_generation;                                           -- exactly 1 row
INSERT INTO saga_instance
  (id, order_id, saga_type, saga_generation, trigger, target_outcome,
   predecessor_saga_id, status, current_step, ...)
 VALUES
  (:newId, :orderId, 'CANCELLATION', :returnedGeneration, :trigger,
   'CANCELLED', :placementId, 'RUNNING', 'FENCE_PARTICIPANTS', ...);
INSERT INTO saga_step ...;                                             -- FENCE_INVENTORY + FENCE_PAYMENT only
INSERT INTO outbox_message ...;                                        -- FenceOrder to Inventory and Payment
COMMIT;
```

Guarantees:
- **Never two controllers:** the placement leaves the active set before the cancellation is inserted; the partial unique index on active sagas rejects any second active saga as a backstop.
- **Atomicity:** a crash before `COMMIT` leaves the placement in control with nothing changed; after `COMMIT`, the ownership transfer, incremented generation, and both fence commands are durable. No compensation command is emitted until both participants acknowledge the fence.
- **Concurrent triggers** (e.g., customer cancel, `PaymentDeclined`, and the pre-commit scheduler at once): the order-row lock serializes them; the first commits the handoff; the others find the placement `HANDED_OFF` and become no-ops (F31). The cancel API then returns `202` with the current order.
- **Refund succession** follows the same pattern: lock order, require `CONFIRMED` with `PLACEMENT` `COMPLETED(CONFIRMED)` (or `QUARANTINED` with a `CLOSE` proving I1), no active saga, and no unresolved case; increment `saga_generation`, insert `REFUND` `RUNNING` at `FENCE_PARTICIPANTS`, set order → `REFUND_PENDING`, and write both fence commands to the outbox (F32).
- **Quarantine assignment (`ASSIGN_INTENT`)** uses one audited transaction: lock the order; verify the claimed `INTENT_UNAVAILABLE` case and that the predecessor is `QUARANTINED` (or unidentifiable only through the explicit storage-corruption recovery path); derive the new saga type from the order-state ownership matrix, never from corrupt saga data; increment `orders.saga_generation`; insert the new saga at `FENCE_PARTICIPANTS` with the quarantined predecessor ID where available; if the order is placement-owned and non-final, set it to `CANCELLING`; resolve the claimed case with `ASSIGN_INTENT`; write only the two `FenceOrder` commands. A new `INTENT_CONFLICT` case is opened if either fence cannot be verified.
- **Fence-only `CLOSE`** locks the order, increments `saga_generation` and records `order_generation_event`, emits `FenceOrder` to both participants with `sagaId = null` and `caseId` as the control operation ID, and creates no business saga. It is idempotent per `caseId`: the case stores `control_operation_id`, `fence_generation`, both participant fence statuses, deadlines, and attempts; a retry/restart reuses the already assigned generation and fence operation rather than incrementing again. The case is resolved only after both acknowledgements and fresh participant queries prove the required invariants; this rejects every delayed command from the quarantined generation.
- **Repairs** lock the order, require no active saga, increment `saga_generation`, insert the repair saga at `FENCE_PARTICIPANTS`, write both fence commands to the outbox, and leave the order state unchanged.

### 6.3 Commands, Replies and Idempotency

| Command (Order → participant) | Definitive replies | Idempotency rule at participant |
|---|---|---|
| `FenceOrder(orderId, expectedPreviousGeneration, newGeneration, controlOperationId, sagaId?, caseId?)` | `OrderFenced(participant, controlOperationId, acceptedGeneration, participantSnapshot)`, `OrderFenceRejected(controlOperationId, reason, acceptedGeneration)` | Idempotent by `(orderId, newGeneration, controlOperationId)`: if `acceptedGeneration = newGeneration` and `lastControlOperationId` matches, return the recorded fence result/current snapshot; otherwise accept only when `acceptedGeneration = expectedPreviousGeneration` and `newGeneration = expectedPreviousGeneration + 1`. Any same-generation request with a different control operation is rejected |
| `ReserveInventory(orderId, sagaGeneration, lines, leaseExpiresAt)` | `InventoryReserved`, `InventoryReservationFailed(reason)`, `StaleSagaCommandRejected` | One reservation per `orderId`; generation must equal the accepted fence generation; repeat at same generation re-emits recorded outcome |
| `CommitInventory(orderId, sagaGeneration)` | `InventoryCommitted`, `InventoryCommitFailed(reason)`, `StaleSagaCommandRejected` | `COMMITTED` → re-emit `InventoryCommitted`; generation must match |
| `ReleaseInventory(orderId, sagaGeneration)` | `InventoryReleased`, `StaleSagaCommandRejected` | `RELEASED`/`EXPIRED`/`FAILED`/`RESTOCKED` → no-op `InventoryReleased`; unknown → tombstone + `InventoryReleased`; never releases `COMMITTED` stock (use `RestockInventory`); generation must match |
| `RestockInventory(orderId, sagaGeneration)` | `InventoryRestocked`, `StaleSagaCommandRejected` | `RESTOCKED` → re-emit `InventoryRestocked`; generation must match |
| `AuthorizePayment(orderId, sagaGeneration, amount, currency)` | `PaymentAuthorized`, `PaymentDeclined(reason)`, `StaleSagaCommandRejected` | One payment per `orderId`; generation must match; repeat re-emits recorded outcome; never a second authorization |
| `CapturePayment(orderId, sagaGeneration)` | `PaymentCaptured`, `PaymentCaptureFailed(reason)` (permanent only), `StaleSagaCommandRejected` | `CAPTURED` → re-emit `PaymentCaptured`; generation must match |
| `VoidPayment(orderId, sagaGeneration)` | `PaymentVoided`, `PaymentVoidRejected(ALREADY_CAPTURED)`, `StaleSagaCommandRejected` | `VOIDED`/`DECLINED`/`EXPIRED`/unknown (tombstone) → `PaymentVoided`; generation must match |
| `RefundPayment(orderId, sagaGeneration, amount, refundAttemptId)` | `PaymentRefunded`, `PaymentRefundFailed(reason)` (permanent only), `StaleSagaCommandRejected` | Same `refundAttemptId` is idempotent. `REFUND_PENDING` reattaches to the existing durable operation; `REFUNDED` returns success. A new attempt ID is required after a definitive permanent failure and explicit operator authorization (§6.8.5). Generation must match |

Every business-saga command payload includes `orderId`, `sagaId`, `step`, `sagaGeneration`, and a stable `operationKey`; replies echo these fields. Participants persist the immutable operation receipt described in §6.8.3.1 in the same transaction as the business effect and reply outbox row. The operation key is stable across delivery retries and new `messageId` values, and unique within its `(orderId, sagaGeneration, sagaId, step)` scope. A fence-only `CLOSE` operation has `sagaId = null`, carries `caseId` plus `controlOperationId = caseId`, and uses step `QUARANTINE_CLOSE_FENCE`; its `OrderFenced` replies echo `caseId` and the new generation. Exactly one of `sagaId` or `caseId` identifies the fence owner. A business reply changes saga/order state **only** if its `sagaId`, `sagaGeneration`, and `step` match the active saga and its step is `IN_FLIGHT`; otherwise it is recorded as a stale/late observation per F17/F27 and never advances the order. `OrderFenced` replies for a saga-owned fence apply only to the matching `controlOperationId` and `FENCE_INVENTORY`/`FENCE_PAYMENT` step; fence-only `CLOSE` replies apply only to the matching claimed `caseId`, control operation, and generation.

**Fence protocol (mandatory for every saga, including initial placement):** each participant stores `acceptedSagaGeneration` in the same database transaction as its order-scoped state. The fence handler locks/creates the per-order `OrderFence` row, checks the exact predecessor generation, advances it by one, updates any existing reservation/payment aggregate's accepted generation, and writes `OrderFenced` plus a participant snapshot to its outbox atomically. If no reservation/payment exists, the fence row itself is the durable tombstone. `OrderFence` and `PaymentOrderFence` rows are never TTL-expired or deleted while any order or message for that order can exist; they must be retained for the order's lifetime and preserved by archival/restore procedures. All business command handlers acquire the same per-order fence lock before checking generation and mutating state. Therefore, if an old command commits first, the fence snapshot observes its effect; if the fence commits first, the old command is rejected. A business command can never raise the accepted generation. Fence requests and acknowledgements are authenticated service-to-service messages; arbitrary clients cannot fence an order.

**Initial placement:** order creation stores `sagaGeneration = 1`; both participants begin at generation 0 (implicit if no fence row exists). The first `ReserveInventory`/`AuthorizePayment` command at generation 1 is accepted only after the Order service has durably established the participant generation-1 fence for both services, using the same two-step acknowledgement protocol. This initial fence is the first `PLACEMENT` stage; no placement business command precedes it.

Two layers of duplicate handling:
- **Same `messageId` delivered twice** (broker redelivery) → `processed_message` dedup; acked and skipped. The reply was already written to the outbox in the original transaction.
- **Same command re-issued with a new `messageId`** (retry after timeout) → business-key idempotency; the participant re-emits the recorded outcome as a new reply, so a lost or delayed reply is recovered.

### 6.4 Placement Saga — Happy Path

```mermaid
sequenceDiagram
    participant C as Client
    participant O as Order (orchestrator)
    participant I as Inventory
    participant P as Payment
    participant N as Notification
    C->>O: POST /orders (Idempotency-Key)
    O->>O: tx: Order PENDING, generation 1 + PLACEMENT RUNNING at FENCE_PARTICIPANTS + outbox[FenceOrder to I and P]
    O-->>C: 202 Accepted + Location
    O->>I: FenceOrder(generation 1, expected 0)
    O->>P: FenceOrder(generation 1, expected 0)
    I->>O: OrderFenced(generation 1, inventory snapshot)
    P->>O: OrderFenced(generation 1, payment snapshot)
    O->>O: tx: both fences verified; outbox[ReserveInventory(leaseExpiresAt, generation 1)]
    O->>I: ReserveInventory
    I->>I: tx: lock fence + reserve atomically + outbox[InventoryReserved]
    I->>O: InventoryReserved
    O->>O: tx: INVENTORY_RESERVED + outbox[AuthorizePayment]
    O->>P: AuthorizePayment
    P->>O: PaymentAuthorized
    O->>O: tx: PAYMENT_AUTHORIZED + outbox[CommitInventory]
    O->>I: CommitInventory
    I->>O: InventoryCommitted
    O->>O: tx: INVENTORY_COMMITTED + outbox[CapturePayment]
    O->>P: CapturePayment
    P->>O: PaymentCaptured
    O->>O: tx: CONFIRMED + PLACEMENT COMPLETED(CONFIRMED) + outbox[OrderConfirmed]
    O->>N: OrderConfirmed
```

### 6.5 Reservation Lease Expires After Payment Authorization (worked example)

Normally impossible because the lease outlasts the pre-commit deadline (§6.7); it can occur only if the orchestrator or broker stalls beyond the safety margin.

```mermaid
sequenceDiagram
    participant O as Order
    participant I as Inventory
    participant P as Payment
    Note over O: PLACEMENT RUNNING, order PAYMENT_AUTHORIZED, CommitInventory in outbox (delayed)
    I->>I: sweeper: RESERVED -> EXPIRED (reserved -= q)
    I->>O: InventoryReservationExpired (informational)
    O->>I: CommitInventory (finally delivered)
    I->>O: InventoryCommitFailed(RESERVATION_EXPIRED)
    O->>O: tx: PLACEMENT HANDED_OFF, CANCELLATION RUNNING (trigger COMMIT_FAILED), order CANCELLING, outbox[VoidPayment, ReleaseInventory]
    O->>P: VoidPayment
    P->>P: AUTHORIZED -> VOIDED
    P->>O: PaymentVoided
    I->>O: InventoryReleased (no-op on EXPIRED)
    O->>O: tx: CANCELLATION COMPLETED(CANCELLED), order CANCELLED, outbox[OrderCancelled(reason=RESERVATION_EXPIRED)]
```

- `InventoryReservationExpired` received while the order is `PAYMENT_AUTHORIZED` does **not** by itself hand off: a `CommitInventory` may be in flight, so the saga waits for the definitive commit reply (uncertainty rule); if none arrives by the step deadline it re-issues `CommitInventory`, which deterministically returns `InventoryCommitFailed(RESERVATION_EXPIRED)`.
- `InventoryReservationExpired` received while the order is `PENDING`/`INVENTORY_RESERVED` → handoff with trigger `RESERVATION_EXPIRED`.
- No automatic re-reservation; the customer is notified and may re-order. Every expiry increments `inventory_reservations_expired_total` and raises a warning alert.

### 6.6 Failure Handling Matrix

"Case" means: in one transaction the saga becomes `SUSPENDED`, a reconciliation case is opened (`OPEN` or `AWAITING_OPERATOR`), `OrderReconciliationRequired` is emitted, and an alert fires. **The order keeps its current state.** Any handoff to `CANCELLATION`, refund succession, repair, or operator-assigned successor must first complete the two-participant generation-fence protocol (§6.2.5–§6.2.6); any compensation commands shown in this matrix are derived and issued only after both fence acknowledgements.

| # | Scenario | Detection | Action | Retries / limits | Final state |
|---|---|---|---|---|---|
| F1 | Insufficient stock | `InventoryReservationFailed` | `PLACEMENT` → `COMPLETED(REJECTED)` | — | `REJECTED` |
| F2 | Payment declined | `PaymentDeclined` | Handoff (`PAYMENT_DECLINED`): `RELEASE_INVENTORY`, `VOID_PAYMENT` (no-op) | F14 | `CANCELLED` |
| F3 | Customer cancel | API | `PENDING`/`INVENTORY_RESERVED`, `PLACEMENT` `RUNNING`, no unresolved case → handoff (`CUSTOMER_CANCEL`); cancellation already active → `202` (idempotent); otherwise `409` | F14 | `CANCELLED` |
| F4 | No reply to `ReserveInventory`/`AuthorizePayment` | Step deadline | Re-issue same idempotent command | `max-step-attempts`, bounded by pre-commit deadline | Continue on reply; otherwise handoff → `CANCELLED` |
| F5 | Pre-commit deadline reached | Saga scheduler | Handoff (`PRE_COMMIT_DEADLINE`) | F14 | `CANCELLED` |
| F6 | Lease expired before commit | `InventoryReservationExpired` / `InventoryCommitFailed(RESERVATION_EXPIRED)` | §6.5 | F14 | `CANCELLED` |
| F7 | `CommitInventory` definitive failure | `InventoryCommitFailed` | Handoff (`COMMIT_FAILED`): `VOID_PAYMENT` + `RELEASE_INVENTORY` | F14 | `CANCELLED` |
| F8 | `CommitInventory` transient failure | Participant consumer error | Participant retries; DLQ + alert; → F9 | Consumer 3–5 attempts | Via F9 |
| F9 | `CommitInventory` unknown outcome | Step deadline | Re-issue; then status query | `max-step-attempts`, then queries within `outcome-resolution-window` | `COMMITTED` → continue; `RESERVED` → re-issue; `EXPIRED`/`RELEASED` → F7; unknown → **case** `OUTCOME_UNRESOLVED` (order stays `PAYMENT_AUTHORIZED`) |
| F10 | `CapturePayment` transient failure | Participant consumer error | Participant retries; DLQ + alert; → F11 | Consumer 3–5 attempts | Via F11 |
| F11 | `CapturePayment` unknown outcome | Step deadline | Re-issue; then status query | As F9 | `CAPTURED` → `CONFIRMED`; `AUTHORIZED` → re-issue; `EXPIRED`/`VOIDED` → F12; unknown → **case** `OUTCOME_UNRESOLVED` (order stays `INVENTORY_COMMITTED`) |
| F12 | `CapturePayment` permanent failure | `PaymentCaptureFailed` | Handoff (`CAPTURE_FAILED`): `RESTOCK_INVENTORY` + `VOID_PAYMENT` (no-op if expired) | F14 | `CANCELLED` |
| F13 | Void on captured payment | `PaymentVoidRejected(ALREADY_CAPTURED)` | Same `CANCELLATION` saga: `VOID_PAYMENT` → `FAILED`, `REFUND_PAYMENT` added; order stays `CANCELLING` | F14 | `CANCELLED` with payment `REFUNDED` |
| F14 | Compensation unacknowledged (transient) | Step deadline / DLQ | Re-issue with exponential backoff + jitter | Until `compensation-retry-window` | Acknowledged → continue; otherwise F23/F24 |
| F15 | Refund permanent failure | `PaymentRefundFailed` | Payment `REFUND_FAILED`; **case** `REFUND_FAILED` (`AWAITING_OPERATOR`); inventory steps continue; order stays `CANCELLING`/`REFUND_PENDING` | Operator | F29 |
| F16 | Duplicate command delivery | `processed_message` / business key | Skip (same `messageId`) or re-emit recorded outcome (new `messageId`) | — | No state change |
| F17 | Duplicate reply for the active saga's step | `sagaId` + `step` | Step no longer `IN_FLIGHT` → ignore (re-emitted outcome is identical by idempotency) | — | No state change |
| F18 | Catalog unavailable during `POST /orders` | Timeout / circuit breaker | `503` + `Retry-After`; no order persisted; idempotency record not completed | 1 retry, 2 s timeout | No order |
| F19 | Orchestrator crash mid-saga | Restart | Resume from `saga_instance`/`saga_step`; outbox re-publishes; scheduler re-evaluates deadlines | — | Completes, hands off, or opens a case |
| F20 | Participant crash mid-processing | Unacked redelivery | Rolled back → reprocessed; committed → dedup + stored outbox reply | — | Exactly one effect |
| F21 | RabbitMQ outage | Relay publish failures | Outbox accumulates; relay retries; deadlines evaluated after recovery under the uncertainty rule | — | Drains on recovery (R6) |
| F22 | Poison message | Deserialization/validation error | Straight to DLQ; alert; replay after fix | 0 retries | DLQ |
| F23 | Refund retry exhaustion (`REFUND` saga or `REFUND_PAYMENT` of a `CANCELLATION`) | `compensation-retry-window` elapsed | **Case** `RETRY_WINDOW_EXHAUSTED` (`OPEN`); order stays `REFUND_PENDING`/`CANCELLING`; decision per §6.8.4 table of the persisted `saga_type` | Auto attempts, then F30 | `REFUNDED`/`CANCELLED` on success; `REFUND_FAILED` → F29. **Never `CONFIRMED`** |
| F24 | Cancellation retry exhaustion (`VOID_PAYMENT`/`RELEASE_INVENTORY`/`RESTOCK_INVENTORY`) | `compensation-retry-window` elapsed | **Case** `RETRY_WINDOW_EXHAUSTED`; order stays `CANCELLING`; `CANCELLATION` table | As F23 | `CANCELLED`. **Never `CONFIRMED`** |
| F25 | Reconciliation run crashes | Claim lease expires | Decisions are applied in one transaction with version checks: crash before apply → case still `CLAIMED` with an expiring lease, nothing applied; crash after apply → case `RESOLVED`, commands durable in outbox. Next run re-claims after `claim-ttl` and re-observes | Next scheduled run | Same outcome as an uninterrupted run |
| F26 | Duplicate reconciliation execution (two instances, or job + operator) | Conditional claim / versions | Only one claimant holds the lease; apply re-checks `version` of order, saga, and case — a loser aborts with no side effects; all commands idempotent; operator actions need `Idempotency-Key` | — | Exactly one resolution |
| F27 | Conflicting or delayed participant replies (for a `HANDED_OFF`/`COMPLETED` saga, a step not `IN_FLIGHT`, or contradicting a status query) | `sagaId`/`step` mismatch, observation version | Never applied to order state; recorded as a fact. If it shows held funds/stock contrary to the **active** saga's target, the active saga adds the needed step (e.g., late `PaymentCaptured` for a handed-off `PLACEMENT` while `CANCELLATION` runs → `REFUND_PAYMENT` added). No active saga → invariant sweep (§6.8.6). Contradictions → re-query; participant state + version is authoritative. During an unresolved case, replies for steps issued by the reconciliation apply step are recorded on those steps (no order change); all other replies only update `last_observation` | F14 | Active saga's own `target_outcome` |
| F28 | Intent unavailable or corrupted (saga fails V1–V5) | Intent validation (§6.8.3) in any handler, scheduler, or run | Fail closed (§6.8.8): no new command derived and no reply applied to Order state; already-published commands may finish until participant fences are acknowledged; saga `SUSPENDED` by status-only update; case `INTENT_UNAVAILABLE` (`AWAITING_OPERATOR`); order unchanged and excluded from automatic processing | Operator | `QUARANTINE_SAGA` → `ASSIGN_INTENT`/`CLOSE` (§6.8.8); `CONFIRMED` never inferred |
| F29 | Compensation failure followed by operator recovery | Case `AWAITING_OPERATOR` | Operator fixes root cause (DLQ replay, simulator fault cleared), then `RETRY`/`RETRY_REFUND`; reconciliation re-observes and resumes toward the persisted target; `CLOSE` only when participant queries prove the invariants | Operator, audited | Saga's own `target_outcome` |
| F30 | Auto-resolution exhausted / reconciliation loop | `auto_attempts ≥ max-auto-attempts` or `max-cases-per-order` within 24 h | Case → `AWAITING_OPERATOR` (`AUTO_RESOLUTION_EXHAUSTED`) | Operator | F29 |
| F31 | Concurrent handoff triggers (customer cancel vs `PaymentDeclined` vs deadline scheduler) | Order-row lock | First transaction hands off with its trigger; others observe `HANDED_OFF` and become no-ops; late replies for the handed-off saga follow F27 | — | One `CANCELLATION` → `CANCELLED` |
| F32 | Duplicate or concurrent admin refund requests | `Idempotency-Key`, order-row lock, active-saga index | Same key → stored response; different key while a `REFUND` saga is active or order not `CONFIRMED` → `409` | — | One `REFUND` → `REFUNDED` |
| F33 | Persisted step contradicts participant state (e.g., `VOID_PAYMENT` `SUCCEEDED` but payment `CAPTURED`; `RESTOCK_INVENTORY` `SUCCEEDED` but reservation `COMMITTED`) | Reply check or reconciliation check C3 (§6.8.4) | **Case** `INTENT_CONFLICT` (`AWAITING_OPERATOR`); no automatic action; alert | Operator | F29 |
| F34 | Saga row or status cannot be read or interpreted (deserialization failure, value unknown to this application version, storage-level corruption) | Load failure | **Fail closed:** counted as active by the creation guard, so no second saga can be created; no new command derived and no reply applied to Order state; already-published participant commands may finish until fenced; case `INTENT_UNAVAILABLE` (`AWAITING_OPERATOR`, `saga_id` if identifiable); alert. Raw row unreadable → order frozen; database-recovery runbook | Operator, DBA | Quarantine (§6.8.8) → `ASSIGN_INTENT`/`CLOSE` |
| F35 | Remaining reservation lease below `required-commit-lease` before `CommitInventory` is first issued | Lease check (§6.7.2) | Commit not issued; handoff (`INSUFFICIENT_LEASE`); fence both participants, then derive and issue `VOID_PAYMENT` + `RELEASE_INVENTORY`; customer notified; warning alert | F14 | `CANCELLED` |
| F36 | Old-generation business command races with a successor `FenceOrder` | Participant per-order fence-row lock | If old command commits first, its effect is included in `OrderFenced` snapshot and successor compensates it; if fence commits first, old command is rejected as stale. No side effect can commit after the fence at the old generation | Deterministic concurrency test | Successor reaches its persisted target |
| F37 | Delayed old-generation command arrives after both participants fenced | Generation check in participant transaction | Reject with `StaleSagaCommandRejected`; record metric/audit observation; do not mutate payment, reservation, or stock | No retry as business command; old saga cannot regain ownership | Successor reaches its persisted target |
| F38 | One participant fence acknowledgement is lost or duplicated (including fence-only `CLOSE`) | Fence step deadline / message dedup | Reissue the same `FenceOrder` for the same generation/control operation; participant returns idempotent fence result and current snapshot. Do not issue business compensation or resolve a `CLOSE` case until both acknowledgements are durably recorded | Bounded retries; then reconciliation case | Successor remains safe and recoverable |
| F39 | Participant reports a generation other than the active saga generation or its exact recorded predecessor | Fence reply or reconciliation pre-check C0 | Case `INTENT_CONFLICT` (`AWAITING_OPERATOR`); no business command; order state unchanged | Operator investigation; never lower a participant generation or skip a generation | Manual audited recovery only |

### 6.7 Timeouts and the Reservation Lease

Configuration (all `@ConfigurationProperties`, validated at startup):

| Property | Default | Meaning |
|---|---|---|
| `dcp.saga.step-timeout` | 30 s | Time to wait for a reply before re-issuing a command |
| `dcp.saga.max-step-attempts` | 3 | Attempts per forward step (initial + re-issues) |
| `dcp.saga.pre-commit-deadline` | 5 min | Absolute deadline, from order creation, by which `CommitInventory` must be issued; otherwise handoff (F5) |
| `dcp.saga.outcome-resolution-window` | 30 min | Time allowed to resolve unknown commit/capture outcomes (F9, F11) before a case is opened |
| `dcp.saga.compensation-retry-window` | 1 h | Time allowed for `CANCELLATION`/`REFUND` steps to be acknowledged (F14) before a case is opened (F23, F24) |
| `dcp.inventory.reservation.safety-margin` | 5 min | Extra lease time beyond the pre-commit deadline |
| `dcp.saga.commit-lease-margin` | 60 s | Spare lease required on top of the commit retry budget (§6.7.2) |
| `dcp.time.max-clock-skew` | 2 s | Assumed maximum skew between database hosts (0 effective locally) |
| `dcp.payment.authorization-ttl` | 7 days | Simulated authorization validity |
| `dcp.reconciliation.claim-ttl` | 2 min | Lease on a case during one reconciliation run |
| `dcp.reconciliation.max-auto-attempts` | 5 | Automatic attempts per case before `AUTO_RESOLUTION_EXHAUSTED` |
| `dcp.reconciliation.backoff` | 1 min → 30 min | Exponential backoff between automatic attempts |
| `dcp.reconciliation.max-cases-per-order` | 3 per 24 h | Loop protection (F30) |

Rules:
1. The orchestrator computes `leaseExpiresAt = orders.created_at + pre-commit-deadline + safety-margin` in SQL (database time, §6.7.1), stores it in `saga_instance.lease_expires_at`, and sends it in `ReserveInventory`. Inventory stores it verbatim and rejects commands whose lease is already in the past by its own database time, or further in the future than a configured maximum.
2. **Startup validation (fail fast):** the Order service refuses to start unless
   - `safety-margin ≥ required-commit-lease` (§6.7.2; implies `safety-margin > 0`),
   - `pre-commit-deadline ≥ 2 × step-timeout × max-step-attempts`,
   - `authorization-ttl > pre-commit-deadline + safety-margin + outcome-resolution-window`,
   - `claim-ttl > 2 × internal status-query timeout`.
3. Because the saga hands off at the pre-commit deadline and the lease lasts at least `safety-margin` longer, a healthy system never sees a lease expire before commit. Expiry is a **safety net** (§6.5, F6, F7).
4. Once `COMMITTED`, a reservation no longer has a lease; capture resolution is governed by `outcome-resolution-window` and the authorization TTL.

#### 6.7.1 Time Authority

| Purpose | Time source | Rule |
|---|---|---|
| Persisted deadlines, leases, and expiries: `step_deadline_at`, `window_deadline_at`, `next_attempt_at`, `claim_expires_at`, `lease_expires_at`, `authorization_expires_at`, `locked_until`, refresh-token and idempotency-record `expires_at`, all `created_at`/`updated_at` | The owning service's **PostgreSQL time** (`now()`, the transaction timestamp) | Computed in SQL as `now() + :duration` and compared in SQL (`WHERE deadline <= now()`). JVM time is never used to compute, store, or compare them. Durations come from typed configuration |
| Times crossing services (`leaseExpiresAt` in `ReserveInventory`) | Derived from the order's database `created_at`; Inventory compares it with **its own** database `now()` | Clock skew between database hosts is bounded by `dcp.time.max-clock-skew` and is part of `required-commit-lease` (§6.7.2). Locally all databases share one PostgreSQL instance (skew 0) |
| Event `occurredAt` | Database time of the transaction that writes the outbox row | Written by the outbox insert |
| In-process logic that never decides a persisted or distributed deadline: JWT `iat`/`exp` issuance and validation, local in-memory rate limiters, HTTP client timeouts (durations), log timestamps | Injected `java.time.Clock` (UTC) | `Instant.now()` without a `Clock` is prohibited |
| Domain decisions that depend on "now" (e.g., "deadline passed?", "lease sufficient?") | The database timestamp read in the same transaction (`SELECT now()` or returned with the locked rows), passed to the domain model as a parameter | The domain model never reads a clock itself, so its decisions are deterministic |

Testing: unit tests pass explicit timestamps (and a fixed `Clock` for in-process logic) into the domain model. Integration tests keep real database time and make deadlines due by writing them relative to the database clock in fixtures (e.g., `UPDATE saga_step SET step_deadline_at = now() - interval '1 second'`), then trigger the scheduler explicitly and wait with Awaitility. No test sleeps and no test shifts the database clock.

#### 6.7.2 Commit-Lease Threshold

```
required-commit-lease = step-timeout × max-step-attempts + max-clock-skew + commit-lease-margin
                      = 30 s × 3 + 2 s + 60 s = 152 s   (defaults)
```

- **Where it is checked:** in the transaction that would issue `CommitInventory` for the **first** time, whether it is the saga engine (after `PaymentAuthorized`), reconciliation (cell L13), or an operator `RETRY`. The check runs in SQL against the database time: `saga_instance.lease_expires_at - now() >= required-commit-lease`.
- **Sufficient:** `CommitInventory` is issued.
- **Insufficient, commit never issued:** `CommitInventory` is **not** issued. The same transaction records `AUTHORIZE_PAYMENT` `SUCCEEDED`, moves the order to `PAYMENT_AUTHORIZED`, and hands off with trigger `INSUFFICIENT_LEASE` (`VOID_PAYMENT` + `RELEASE_INVENTORY`, F35). Reconciliation applies cell L15. The customer is notified as for lease expiry, and `saga_handoffs_total{trigger="INSUFFICIENT_LEASE"}` raises a warning alert.
- **Commit already issued:** the threshold no longer applies. Under the uncertainty rule the saga re-issues and queries (O3, cell L14); Inventory decides definitively: `COMMITTED`, or `InventoryCommitFailed(RESERVATION_EXPIRED)` → handoff (F7).
- **Healthy-path guarantee:** startup requires `safety-margin ≥ required-commit-lease`. A commit issued no later than the pre-commit deadline therefore always has at least `safety-margin` of lease left, and the check fails only when the system is stressed.
- **Tests:** unit tests for the computation and both sides of the boundary (remaining lease = threshold − 1 s, = threshold, + 1 s) with explicit timestamps; an integration test that sets `lease_expires_at` relative to the database time and asserts the `INSUFFICIENT_LEASE` handoff (F35); a startup test that rejects `safety-margin < required-commit-lease`.


### 6.8 Reconciliation

#### 6.8.1 When a case is opened

| Reason | Opened by | Initial case status |
|---|---|---|
| `OUTCOME_UNRESOLVED` | F9, F11 | `OPEN` |
| `RETRY_WINDOW_EXHAUSTED` | F23, F24 | `OPEN` |
| `REFUND_FAILED` | F15 | `AWAITING_OPERATOR` |
| `INTENT_UNAVAILABLE` | F28, F34 | `AWAITING_OPERATOR` |
| `INTENT_CONFLICT` | F33; decision-table cells marked "conflict" | `AWAITING_OPERATOR` |
| `INVARIANT_VIOLATION` | Invariant sweep on `CONFIRMED`/`REJECTED` orders (§6.8.6) | `AWAITING_OPERATOR` |
| `AUTO_RESOLUTION_EXHAUSTED` | F30 (set on an existing case) | `AWAITING_OPERATOR` |

Opening a case (one transaction, order row locked): insert the case, set the saga `SUSPENDED` (except `INVARIANT_VIOLATION`/`INTENT_UNAVAILABLE`, §5.2.4 I8), write `OrderReconciliationRequired` to the outbox. Order state and step state are not touched.

#### 6.8.2 Execution (job and operator use the same path)

1. **Claim** (short transaction): `UPDATE reconciliation_case SET status = 'CLAIMED', claimed_by = :me, claim_expires_at = now() + claim-ttl, version = version + 1 WHERE id = :id AND (status = 'OPEN' AND next_attempt_at <= now() OR status = 'CLAIMED' AND claim_expires_at < now())`. Operator actions additionally accept `status = 'AWAITING_OPERATOR'`. Zero rows → someone else owns it; stop.
2. **Validate intent** (§6.8.3). Invalid → case `AWAITING_OPERATOR` (`INTENT_UNAVAILABLE`); stop.
3. **Observe** (no transaction): query `GET /internal/v1/reservations?orderId=` and `GET /internal/v1/payments?orderId=` with service tokens; record states and participant versions in `last_observation`. A participant unreachable → case `OPEN`, `auto_attempts += 1`, backoff; stop.
4. **Reconcile issued effects before deciding** (§6.8.3.1). Using the fresh participant observations and exact operation receipts, derive proposed `SUCCEEDED`/`FAILED` step outcomes and the legal order transition; do not write them yet. If no exact receipt exists, the effect cannot be attributed, the receipt conflicts with the snapshot, or the operation is still pending, do not infer success: use the decision matrix/status-query/retry rules or open `INTENT_CONFLICT` as specified. A participant's aggregate state alone is never sufficient evidence of command provenance.
5. **Decide** with the decision matrix of the persisted `saga_type` (§6.8.4), using the proposed reconciled step facts. Possible results: `COMPLETE` (at the persisted `target_outcome`, or `REJECTED` for placement), `RESUME` (own outstanding steps), `HANDOFF` (`PLACEMENT` only), `AWAITING_OPERATOR`.
6. **Apply** (one transaction, order row locked first): re-check `version` of order, saga, and case against the claim (any change → case `OPEN`, re-observe next run); persist reconstructed step outcomes with `outcome_source = RECONCILIATION` and receipt identity/version; apply only the owning saga's legal order transition; advance `current_step`; write next commands to the outbox; set case `RESOLVED` with `resolution`, or `AWAITING_OPERATOR`. The reconstructed outcome, order transition, step advancement, and next outbox command are atomic.
7. Automatic runs never claim `AWAITING_OPERATOR` cases.

#### 6.8.3 Intent validation

Automatic resolution is allowed only if all checks pass; otherwise F28 applies.

| Check | Rule |
|---|---|
| V1 | Exactly one active saga exists for the order and it is the case's `saga_id`, status `SUSPENDED` |
| V2 | `saga_type`, `trigger`, `target_outcome` are known values and a valid combination; `predecessor_saga_id` chain matches §6.2.2 |
| V3 | The order state is owned by `saga_type`: `PLACEMENT` → {`PENDING`, `INVENTORY_RESERVED`, `PAYMENT_AUTHORIZED`, `INVENTORY_COMMITTED`}; `CANCELLATION` → `CANCELLING` (or `CANCELLED` with trigger `INVARIANT_REPAIR` or `OPERATOR_ASSIGNED`); `REFUND` → `REFUND_PENDING` (or `REFUNDED` with trigger `INVARIANT_REPAIR` or `OPERATOR_ASSIGNED`) |
| V4 | `current_step` and `saga_step` rows match the catalogue: no step `SUCCEEDED` whose predecessor stage is not `SUCCEEDED`; `current_step` equals the stage of the earliest non-final forward step |
| V5 | The order state matches `current_step` for `PLACEMENT` (`RESERVE_INVENTORY` ↔ `PENDING`, `AUTHORIZE_PAYMENT` ↔ `INVENTORY_RESERVED`, `COMMIT_INVENTORY` ↔ `PAYMENT_AUTHORIZED`, `CAPTURE_PAYMENT` ↔ `INVENTORY_COMMITTED`); a step whose success is being reconstructed from an exact participant operation receipt is evaluated against the state immediately before that transition |

#### 6.8.3.1 Reconstructing a lost reply from participant operation receipts

A participant aggregate snapshot is not, by itself, proof that a particular saga command succeeded. Inventory and Payment must persist an immutable operation receipt in the same local transaction as each command's business effect and reply outbox row. A receipt contains at least `orderId`, `sagaGeneration`, `sagaId`, `step`, `operationKey`, command type, definitive outcome, resulting participant state, participant version, and completion time. `operationKey` is the command's stable business idempotency key; a redelivery with a new `messageId` refers to the same receipt. Participant status-query and `OrderFenced` snapshots expose the relevant receipts (or a bounded, queryable receipt history) as well as aggregate state and version.

For an `IN_FLIGHT` step, Order may reconstruct success only when all of the following hold: (a) the persisted step proves that this exact command was issued by the active saga at the active generation; (b) the participant receipt matches the exact `orderId`, `sagaGeneration`, `sagaId`, `step`, command type, and `operationKey`; (c) the receipt is definitive and its resulting state is consistent with the post-fence snapshot; and (d) no later participant operation makes the claimed result ambiguous. The Order transaction records the step as `SUCCEEDED`, stores `outcome_source = RECONCILIATION` and the receipt identity/version, performs only the owning saga's legal order-state transition, and advances `current_step`. The next command is written to the outbox in that same transaction. A reconstructed failure is recorded as `FAILED` and follows the ordinary definitive-failure transition. Pending, absent, conflicting, or un-attributable receipts never become success by inference; retain/retry/status-query or route to `INTENT_CONFLICT`/operator handling.

This applies uniformly to `RESERVE_INVENTORY`, `AUTHORIZE_PAYMENT`, `COMMIT_INVENTORY`, `CAPTURE_PAYMENT`, `VOID_PAYMENT`, `RELEASE_INVENTORY`, `RESTOCK_INVENTORY`, and `REFUND_PAYMENT`. For parallel compensation steps, each receipt is reconciled independently; the saga completes only when every required step is `SUCCEEDED` or `NOT_REQUIRED` and the participant states satisfy the relevant invariant. In particular, `PENDING + inventory RESERVED` with `RESERVE_INVENTORY IN_FLIGHT` becomes `INVENTORY_RESERVED` only if the exact reservation receipt proves that this saga's reserve command succeeded; then the saga advances to `AUTHORIZE_PAYMENT`. A reservation state without that receipt is a conflict, not a reason to authorize payment.

Tests must cover a lost reply after the participant transaction commits for every command type, restart before reconciliation, duplicate/replayed replies, an effect from an earlier generation, an effect with no matching issued step, receipt/snapshot disagreement, and a participant operation still pending. No test may treat aggregate state alone as sufficient proof.

#### 6.8.4 Decision Matrices and Expected Outcomes

The matrices cover **every combination** of saga type, order state, payment state, and reservation state. The order-state dimension is fixed by V3/V5: each saga type is reconciled only in its owned states, and placement cells additionally use `current_step`. **Generation is checked before any matrix cell is evaluated:** both participant snapshots must report `acceptedSagaGeneration = saga.sagaGeneration`. If a participant reports exactly the expected predecessor generation, the apply transaction may reissue its idempotent `FenceOrder`; it must not issue a business command until the fence acknowledgement is verified. If a participant reports any other generation (lower than the expected predecessor or already ahead without a matching recorded fence), open `INTENT_CONFLICT` (`AWAITING_OPERATOR`). Every matrix below is evaluated only after both fences are verified for the active saga generation. Pre-checks run first, in order:

| Pre-check | Condition | Result |
|---|---|---|
| C0 | Either participant's `acceptedSagaGeneration` is not the active saga generation or its exact predecessor generation | If exactly at the expected predecessor, reissue only `FenceOrder` and wait; any other value opens `AWAITING_OPERATOR` (`INTENT_CONFLICT`). No business command is issued |
| C1 | Intent validation fails (§6.8.3) | Case `AWAITING_OPERATOR` (`INTENT_UNAVAILABLE`); §6.8.8 |
| C2 | A participant is unreachable | Case `OPEN`, `auto_attempts += 1`, backoff |
| C3 | A step recorded `SUCCEEDED` whose effect the participant does not show (e.g., `VOID_PAYMENT` `SUCCEEDED` but payment `AUTHORIZED`/`CAPTURED`; `RESTOCK_INVENTORY` `SUCCEEDED` but reservation `COMMITTED`; `CAPTURE_PAYMENT` `SUCCEEDED` but payment neither `CAPTURED` nor a refund state) | Case `AWAITING_OPERATOR` (`INTENT_CONFLICT`) |
| C4 | The participant shows an effect of a command no saga of this order ever issued (e.g., a payment exists but `AUTHORIZE_PAYMENT` was never issued; a refund state but no `REFUND_PAYMENT` step in any saga) | Case `AWAITING_OPERATOR` (`INTENT_CONFLICT`) |

Payment groups: **P0** = none, `DECLINED`, `VOIDED`, `EXPIRED` (no funds held) · **PA** = `AUTHORIZED` · **PC** = `CAPTURED` · **PRP** = `REFUND_PENDING` · **PRF** = `REFUND_FAILED` · **PRD** = `REFUNDED`.
Reservation groups: **RN** = none · **RF** = `FAILED` · **RR** = `RESERVED` · **RX** = `RELEASED`, `EXPIRED` · **RC** = `COMMITTED` · **RS** = `RESTOCKED` · **RD** ("inventory done") = RN, RF, RX, RS.

**How to read the outcome tables.** Every cell names: the **commands** written to the outbox in the apply transaction; the **participant states** expected once they succeed; the **order state** at apply and after success; the **saga status** at apply and after success; the **case status** set at apply; and the **outcome codes** (O1–O8 below) that define what happens on timeout, duplicate reply, or permanent failure of each issued command. Shared rules:

- A case set to `RESOLVED` is final. A later failure of a resumed saga opens a **new** case (counted for F30).
- **Conflict** = no command; order unchanged; saga stays `SUSPENDED`; case `AWAITING_OPERATOR` (`INTENT_CONFLICT`); resolved only by an operator action (§6.8.5).
- **Handoff** decisions use trigger `RECONCILIATION_DECISION` and follow §6.2.6 exactly; the placement case is resolved `RESOLVED(HANDOFF)` and the new `CANCELLATION` saga then completes by rule K2.
- "Resume at X" may advance the order only **forward** along `PLACEMENT` transitions to the state that matches step X (V5) and only through steps the saga has issued. If the order is already ahead of that state, the cell is a conflict.

**Outcome codes for issued commands** (apply identically whether a command was issued by the saga engine, by reconciliation, or by an operator action):

| Code | Command | Timeout (no definitive reply by `step_deadline_at`) | Duplicate or late reply | Permanent failure reply |
|---|---|---|---|---|
| O1 | `ReserveInventory` | Re-issue up to `max-step-attempts` within the pre-commit deadline (F4), then handoff `RESERVE_ATTEMPTS_EXHAUSTED` | Step no longer `IN_FLIGHT` → ignored (F17); reply for a non-active saga → F27 | `InventoryReservationFailed` → `COMPLETE(REJECTED)` (F1) |
| O2 | `AuthorizePayment` | As O1; then handoff `AUTHORIZE_ATTEMPTS_EXHAUSTED` | As O1 | `PaymentDeclined` → handoff `PAYMENT_DECLINED` (F2) |
| O3 | `CommitInventory` | Re-issue, then status query within `outcome-resolution-window` (F9); still unknown → new case `OUTCOME_UNRESOLVED`; never compensated while unknown | As O1 | `InventoryCommitFailed` → handoff `COMMIT_FAILED` (F7) |
| O4 | `CapturePayment` | As O3 (F11) | As O1 | `PaymentCaptureFailed` → handoff `CAPTURE_FAILED` (F12) |
| O5 | `VoidPayment` | Re-issue with backoff within `compensation-retry-window` (F14); then new case `RETRY_WINDOW_EXHAUSTED` (F24) | As O1 | No failure reply exists. `PaymentVoidRejected(ALREADY_CAPTURED)` → `VOID_PAYMENT` `FAILED`, `REFUND_PAYMENT` added and issued, order stays `CANCELLING` (F13) |
| O6 | `ReleaseInventory` | As O5 (F24) | As O1 | None: always succeeds (no-op or tombstone). A poison message reaches the DLQ and follows the timeout path |
| O7 | `RestockInventory` | As O5 (F24 in `CANCELLATION`, F23 in `REFUND`) | As O1 | None (as O6) |
| O8 | `RefundPayment` | As O5; then new case `RETRY_WINDOW_EXHAUSTED` (F23) | As O1; the participant never starts a second refund | `PaymentRefundFailed` → payment `REFUND_FAILED`, new case `REFUND_FAILED` (`AWAITING_OPERATOR`) (F15); order unchanged |

Whenever a new case is opened by O1–O8, the saga becomes `SUSPENDED` and the order keeps its state. A command issued **while the case stays open** (cells marked "+ operator") cannot open a second case: its timeout is recorded on the step and in `last_observation`, and the operator's next `RETRY` re-issues it.

**Completion rules** (applied in the transaction that records the deciding reply; no extra participant query):

| Rule | Saga | Condition | Effects |
|---|---|---|---|
| K1 | `PLACEMENT` | `PaymentCaptured` for the `IN_FLIGHT` `CAPTURE_PAYMENT` step | Order `CONFIRMED`; saga `COMPLETED(CONFIRMED)`; `OrderConfirmed` |
| K2 | `CANCELLATION` | Every step `SUCCEEDED` or `NOT_REQUIRED` (a `VOID_PAYMENT` `FAILED` with `ALREADY_CAPTURED` counts as done once `REFUND_PAYMENT` is `SUCCEEDED`) | Order `CANCELLED` (repair: unchanged); saga `COMPLETED(CANCELLED)`; `OrderCancelled(fundsReturnedBy = NONE \| VOID \| REFUND)` (not re-emitted for repairs) |
| K3 | `REFUND` | `REFUND_PAYMENT` and `RESTOCK_INVENTORY` both `SUCCEEDED` | Order `REFUNDED` (repair: unchanged); saga `COMPLETED(REFUNDED)`; `OrderRefunded` (not re-emitted for repairs) |

##### `PLACEMENT` (order `PENDING` … `INVENTORY_COMMITTED`; `target_outcome` `CONFIRMED`)

| Payment \ Reservation | RN | RF | RR | RX | RC | RS |
|---|---|---|---|---|---|---|
| **P0** | L1 / L2 / L3 | L4 / L5 | L6 / L7 | L8 | L9 / L10 | L11 |
| **PA** | L12 | L12 | L13 / L14 / L15 | L16 | L17 | L18 |
| **PC** | L19 | L19 | L19 | L19 | **L20** / L21 | L22 |
| **PRP / PRF / PRD** | L23 | L23 | L23 | L23 | L23 | L23 |

| Cell | Condition | Decision | Commands | Participant after success | Order: at apply → after success | Saga: at apply → after success | Case at apply | On failure |
|---|---|---|---|---|---|---|---|---|
| L1 | P0×RN; payment none; `RESERVE_INVENTORY` `IN_FLIGHT`; pre-commit deadline not passed | Resume | `ReserveInventory` (re-issue, same lease) | Reservation `RESERVED` | `PENDING` → `INVENTORY_RESERVED`, then the normal path to `CONFIRMED` (K1) | `SUSPENDED` → `RUNNING` | `RESOLVED(RESUME)` | O1 |
| L2 | P0×RN; payment none; otherwise | Handoff | `ReleaseInventory` (tombstone); payment step `NOT_REQUIRED` | Reservation `RELEASED` (tombstone) | `PENDING` → `CANCELLING` → `CANCELLED` (K2) | `PLACEMENT` → `HANDED_OFF`; `CANCELLATION` `RUNNING` → `COMPLETED(CANCELLED)` | `RESOLVED(HANDOFF)` | O6 |
| L3 | P0×RN; payment `DECLINED`/`VOIDED`/`EXPIRED` | Conflict (authorization implies a prior reservation) | — | — | Unchanged | `SUSPENDED` | `AWAITING_OPERATOR` | — |
| L4 | P0×RF; payment none; `AUTHORIZE_PAYMENT` never issued | Complete | — | — | `PENDING` → `REJECTED` | `SUSPENDED` → `COMPLETED(REJECTED)`; `OrderRejected` | `RESOLVED(COMPLETE)` | — |
| L5 | P0×RF; otherwise | Conflict | — | — | Unchanged | `SUSPENDED` | `AWAITING_OPERATOR` | — |
| L6 | P0×RR; payment none; `AUTHORIZE_PAYMENT` `PENDING`/`IN_FLIGHT`; pre-commit deadline not passed | Resume at `AUTHORIZE_PAYMENT` | `AuthorizePayment` | Payment `AUTHORIZED` | `PENDING`/`INVENTORY_RESERVED` → `INVENTORY_RESERVED` at apply → `PAYMENT_AUTHORIZED` → … → `CONFIRMED` (K1) | `SUSPENDED` → `RUNNING` | `RESOLVED(RESUME)` | O2 |
| L7 | P0×RR; deadline passed, or payment `DECLINED`/`VOIDED`/`EXPIRED` | Handoff | `ReleaseInventory`; `VoidPayment` if `AUTHORIZE_PAYMENT` was ever issued (tombstones a late authorization) | Reservation `RELEASED`; payment `VOIDED` or unchanged final state | → `CANCELLING` → `CANCELLED` (K2) | `HANDED_OFF`; `CANCELLATION` `RUNNING` → `COMPLETED(CANCELLED)` | `RESOLVED(HANDOFF)` | O5, O6 |
| L8 | P0×RX | Handoff | `ReleaseInventory` (no-op); `VoidPayment` if `AUTHORIZE_PAYMENT` was ever issued (no-op/tombstone) | Unchanged | → `CANCELLING` → `CANCELLED` (K2) | As L7 | `RESOLVED(HANDOFF)` | O5, O6 |
| L9 | P0×RC; payment `VOIDED`/`EXPIRED` (capture impossible) | Handoff | `RestockInventory`; `VoidPayment` (no-op) | Reservation `RESTOCKED` | → `CANCELLING` → `CANCELLED` (K2) | As L7 | `RESOLVED(HANDOFF)` | O5, O7 |
| L10 | P0×RC; payment none or `DECLINED` | Conflict (commit requires a prior authorization) | — | — | Unchanged | `SUSPENDED` | `AWAITING_OPERATOR` | — |
| L11 | P0×RS | Conflict | — | — | Unchanged | `SUSPENDED` | `AWAITING_OPERATOR` | — |
| L12 | PA×RN, PA×RF | Conflict | — | — | Unchanged | `SUSPENDED` | `AWAITING_OPERATOR` | — |
| L13 | PA×RR; `COMMIT_INVENTORY` never issued; pre-commit deadline not passed; remaining lease ≥ `required-commit-lease` (§6.7.2) | Resume at `COMMIT_INVENTORY` | `CommitInventory` | Reservation `COMMITTED` | `INVENTORY_RESERVED`/`PAYMENT_AUTHORIZED` → `PAYMENT_AUTHORIZED` at apply → `INVENTORY_COMMITTED` → `CONFIRMED` (K1) | `SUSPENDED` → `RUNNING` | `RESOLVED(RESUME)` | O3 |
| L14 | PA×RR; `COMMIT_INVENTORY` already issued (any remaining lease) | Resume (uncertainty rule: never compensate a possibly pending commit) | `CommitInventory` (re-issue) | `COMMITTED`, or definitive `InventoryCommitFailed(RESERVATION_EXPIRED)` | `PAYMENT_AUTHORIZED` → `INVENTORY_COMMITTED` → `CONFIRMED` (K1); on commit failure → handoff → `CANCELLED` | `SUSPENDED` → `RUNNING` | `RESOLVED(RESUME)` | O3 |
| L15 | PA×RR; `COMMIT_INVENTORY` never issued; deadline passed or remaining lease < `required-commit-lease` | Handoff | `VoidPayment`, `ReleaseInventory` | Payment `VOIDED`; reservation `RELEASED` | → `CANCELLING` → `CANCELLED` (K2) | As L7 | `RESOLVED(HANDOFF)` | O5, O6 |
| L16 | PA×RX | Handoff | `VoidPayment`, `ReleaseInventory` (no-op) | Payment `VOIDED` | → `CANCELLING` → `CANCELLED` (K2) | As L7 | `RESOLVED(HANDOFF)` | O5, O6 |
| L17 | PA×RC | Resume at `CAPTURE_PAYMENT` | `CapturePayment` | Payment `CAPTURED` | `PAYMENT_AUTHORIZED`/`INVENTORY_COMMITTED` → `INVENTORY_COMMITTED` at apply → `CONFIRMED` (K1) | `SUSPENDED` → `RUNNING` → `COMPLETED(CONFIRMED)` | `RESOLVED(RESUME)` | O4 |
| L18 | PA×RS | Conflict | — | — | Unchanged | `SUSPENDED` | `AWAITING_OPERATOR` | — |
| L19 | PC × RN/RF/RR/RX | Conflict (capture before commit violates sequential completion; the operator may `HANDOFF_TO_CANCELLATION`, which refunds) | — | — | Unchanged | `SUSPENDED` | `AWAITING_OPERATOR` | — |
| **L20** | PC×RC; amount and currency equal the order total; lines equal the order lines; no other saga ever existed for the order | **Complete — the only cell in any matrix that yields `CONFIRMED`** | — | — | → `CONFIRMED` | `SUSPENDED` → `COMPLETED(CONFIRMED)`; `OrderConfirmed` | `RESOLVED(COMPLETE)` | — |
| L21 | PC×RC; any mismatch | Conflict | — | — | Unchanged | `SUSPENDED` | `AWAITING_OPERATOR` | — |
| L22 | PC×RS | Conflict | — | — | Unchanged | `SUSPENDED` | `AWAITING_OPERATOR` | — |
| L23 | PRP/PRF/PRD × any | Conflict (`PLACEMENT` never refunds) | — | — | Unchanged | `SUSPENDED` | `AWAITING_OPERATOR` | — |

##### `CANCELLATION` (order `CANCELLING`, or `CANCELLED` for `INVARIANT_REPAIR`/`OPERATOR_ASSIGNED`; `target_outcome` `CANCELLED`)

Payment command by row: P0 none · PA `VoidPayment` · PC and PRP `RefundPayment` (for PRP an idempotent re-issue; the participant replies when the pending refund completes) · PRF none (operator `RETRY_REFUND`) · PRD none. Inventory command by column: RD none · RR `ReleaseInventory` · RC `RestockInventory`.

| Cell | Commands | Participant after success | Order: at apply → after success | Saga: at apply → after success | Case at apply | On failure |
|---|---|---|---|---|---|---|
| X1 P0×RD | — | Already in the I2 sets | `CANCELLING` → `CANCELLED` at apply (repair: unchanged) | `SUSPENDED` → `COMPLETED(CANCELLED)` | `RESOLVED(COMPLETE)` | — |
| X2 P0×RR | `ReleaseInventory` | `RELEASED` | `CANCELLING` → `CANCELLED` (K2) | `SUSPENDED` → `RUNNING` → `COMPLETED(CANCELLED)` | `RESOLVED(RESUME)` | O6 |
| X3 P0×RC | `RestockInventory` | `RESTOCKED` | `CANCELLING` → `CANCELLED` (K2) | As X2 | `RESOLVED(RESUME)` | O7 |
| X4 PA×RD | `VoidPayment` | `VOIDED` (if a capture raced: `REFUNDED` via F13) | `CANCELLING` → `CANCELLED` (K2) | As X2 | `RESOLVED(RESUME)` | O5 |
| X5 PA×RR | `VoidPayment`, `ReleaseInventory` | `VOIDED`, `RELEASED` | `CANCELLING` → `CANCELLED` (K2) | As X2 | `RESOLVED(RESUME)` | O5, O6 |
| X6 PA×RC | `VoidPayment`, `RestockInventory` | `VOIDED`, `RESTOCKED` | `CANCELLING` → `CANCELLED` (K2) | As X2 | `RESOLVED(RESUME)` | O5, O7 |
| X7 PC×RD | `RefundPayment` | `REFUNDED` | `CANCELLING` → `CANCELLED` with payment `REFUNDED` (K2, `fundsReturnedBy = REFUND`) | As X2 | `RESOLVED(RESUME)` | O8 |
| X8 PC×RR | `RefundPayment`, `ReleaseInventory` | `REFUNDED`, `RELEASED` | As X7 | As X2 | `RESOLVED(RESUME)` | O8, O6 |
| X9 PC×RC | `RefundPayment`, `RestockInventory` | `REFUNDED`, `RESTOCKED` | As X7 | As X2 | `RESOLVED(RESUME)` | O8, O7 |
| X10 PRP×RD | `RefundPayment` (re-issue) | `REFUNDED` | As X7 | As X2 | `RESOLVED(RESUME)` | O8 |
| X11 PRP×RR | `RefundPayment` (re-issue), `ReleaseInventory` | `REFUNDED`, `RELEASED` | As X7 | As X2 | `RESOLVED(RESUME)` | O8, O6 |
| X12 PRP×RC | `RefundPayment` (re-issue), `RestockInventory` | `REFUNDED`, `RESTOCKED` | As X7 | As X2 | `RESOLVED(RESUME)` | O8, O7 |
| X13 PRF×RD | — | — | `CANCELLING` unchanged | `SUSPENDED` | `AWAITING_OPERATOR` (`REFUND_FAILED`) | Operator `RETRY_REFUND` → continues as X10 |
| X14 PRF×RR | `ReleaseInventory` (+ operator) | `RELEASED` | `CANCELLING` unchanged until refunded | `SUSPENDED` | `AWAITING_OPERATOR` (`REFUND_FAILED`) | O6 (recorded on the step); then as X13 |
| X15 PRF×RC | `RestockInventory` (+ operator) | `RESTOCKED` | As X14 | `SUSPENDED` | `AWAITING_OPERATOR` (`REFUND_FAILED`) | O7 (recorded on the step); then as X13 |
| X16 PRD×RD | — | Already in the I2 sets | `CANCELLING` → `CANCELLED` at apply (repair: unchanged) | `SUSPENDED` → `COMPLETED(CANCELLED)` | `RESOLVED(COMPLETE)` | — |
| X17 PRD×RR | `ReleaseInventory` | `RELEASED` | `CANCELLING` → `CANCELLED` (K2, `fundsReturnedBy = REFUND`) | As X2 | `RESOLVED(RESUME)` | O6 |
| X18 PRD×RC | `RestockInventory` | `RESTOCKED` | As X17 | As X2 | `RESOLVED(RESUME)` | O7 |

No cell yields `CONFIRMED`, `REFUND_PENDING`, or `REFUNDED`.

**Cancellation after payment capture** (reached through F13, F27, cells X7–X12, X14–X18, or an operator handoff from L19):

1. The `CANCELLATION` saga holds `REFUND_PAYMENT` `IN_FLIGHT`; the order is `CANCELLING`; the payment moves `CAPTURED → REFUND_PENDING`.
2. `PaymentRefunded` records `REFUND_PAYMENT` `SUCCEEDED`. If the inventory step is also `SUCCEEDED`, **the same transaction** applies K2: saga `COMPLETED(CANCELLED)`, order **`CANCELLED`**, `OrderCancelled(fundsReturnedBy = REFUND)`; payment is `REFUNDED`, reservation `RELEASED`/`EXPIRED`/`RESTOCKED` (I2 holds).
3. If the inventory step is still outstanding, the order stays `CANCELLING` and K2 fires when its reply arrives.
4. `PaymentRefundFailed` → payment `REFUND_FAILED`, new case `REFUND_FAILED` (`AWAITING_OPERATOR`), order stays `CANCELLING`; after the operator's `RETRY_REFUND` the flow continues at step 1.
5. No refund reply within the window → O8 (case `RETRY_WINDOW_EXHAUSTED`; reconciliation re-observes and applies X7–X18).

The order never becomes `REFUNDED` on this path (`REFUNDED` belongs to the `REFUND` saga), and it never becomes `CANCELLED` before the payment is `REFUNDED`.

##### `REFUND` (order `REFUND_PENDING`, or `REFUNDED` for `INVARIANT_REPAIR`/`OPERATOR_ASSIGNED`; `target_outcome` `REFUNDED`)

| Cell | Commands | Participant after success | Order: at apply → after success | Saga: at apply → after success | Case at apply | On failure |
|---|---|---|---|---|---|---|
| Y1 PC×RC | `RefundPayment`, `RestockInventory` | `REFUNDED`, `RESTOCKED` | `REFUND_PENDING` → `REFUNDED` (K3) | `SUSPENDED` → `RUNNING` → `COMPLETED(REFUNDED)` | `RESOLVED(RESUME)` | O8, O7 |
| Y2 PC×RS | `RefundPayment` | `REFUNDED` | `REFUND_PENDING` → `REFUNDED` (K3) | As Y1 | `RESOLVED(RESUME)` | O8 |
| Y3 PRP×RC | `RefundPayment` (re-issue), `RestockInventory` | `REFUNDED`, `RESTOCKED` | As Y1 | As Y1 | `RESOLVED(RESUME)` | O8, O7 |
| Y4 PRP×RS | `RefundPayment` (re-issue) | `REFUNDED` | As Y1 | As Y1 | `RESOLVED(RESUME)` | O8 |
| Y5 PRF×RC | `RestockInventory` (+ operator) | `RESTOCKED` | `REFUND_PENDING` unchanged until refunded | `SUSPENDED` | `AWAITING_OPERATOR` (`REFUND_FAILED`) | O7 (recorded on the step); operator `RETRY_REFUND` → as Y4 |
| Y6 PRF×RS | — | — | `REFUND_PENDING` unchanged | `SUSPENDED` | `AWAITING_OPERATOR` (`REFUND_FAILED`) | Operator `RETRY_REFUND` → as Y4 |
| Y7 PRD×RC | `RestockInventory` | `RESTOCKED` | `REFUND_PENDING` → `REFUNDED` (K3) | As Y1 | `RESOLVED(RESUME)` | O7 |
| Y8 PRD×RS | — | Already in the I4 sets | `REFUND_PENDING` → `REFUNDED` at apply (repair: unchanged) | `SUSPENDED` → `COMPLETED(REFUNDED)` | `RESOLVED(COMPLETE)` | — |
| Y9 PC/PRP/PRF/PRD × RN/RF/RR/RX | Conflict (a refund requires a prior commit) | — | Unchanged | `SUSPENDED` | `AWAITING_OPERATOR` (`INTENT_CONFLICT`) | — |
| Y10 P0/PA × any | Conflict (a refund requires a prior capture) | — | Unchanged | `SUSPENDED` | `AWAITING_OPERATOR` (`INTENT_CONFLICT`) | — |

No cell yields `CONFIRMED`, `CANCELLING`, or `CANCELLED`.

#### 6.8.5 Operator actions

`POST /api/v1/admin/reconciliation-cases/{caseId}/actions` — ADMIN only, `Idempotency-Key` required, mandatory `note`, executed through the same claim → validate → observe → apply path (§6.8.2) and recorded in `reconciliation_case_event`. Example request body:

```json
{
  "action": "RETRY_REFUND",
  "note": "Refund simulator fault cleared; retrying refund for order 0193a1b2-6a00-7b11-8c22-3d4e5f6a7b8c"
}
```

| Action | Allowed when | Effect |
|---|---|---|
| `RETRY` | Case `AWAITING_OPERATOR` or `OPEN` | Resets `auto_attempts`; runs the decision matrix immediately; conflicts remain conflicts |
| `RETRY_REFUND` | Payment `REFUND_FAILED`; saga `CANCELLATION` or `REFUND` | Creates a fresh `refundAttemptId`, issues `RefundPayment` with operator authorization (`REFUND_FAILED → REFUND_PENDING`); resumes the saga. A retry while an attempt is `REFUND_PENDING` reattaches to that same durable attempt and does not create another charge/refund operation |
| `HANDOFF_TO_CANCELLATION` | Saga `PLACEMENT` `SUSPENDED` with `INTENT_CONFLICT` or `OUTCOME_UNRESOLVED` | Pre-handoff participant queries are advisory. The action creates the successor generation and both `FenceOrder` commands atomically; compensation is allowed only after both `OrderFenced` replies provide authoritative snapshots. If a participant is unreachable or reports a generation conflict, no compensation is issued and the case remains unresolved/opens `INTENT_CONFLICT` |
| `QUARANTINE_SAGA` | Case `INTENT_UNAVAILABLE` | Snapshot + version-checked `→ QUARANTINED`; this action derives no new business command and leaves order state unchanged (§6.8.8). Already-published participant commands may still finish until successor fencing |
| `ASSIGN_INTENT` | Case `INTENT_UNAVAILABLE`, and the suspect saga is `QUARANTINED` (or no saga row exists after database recovery) | Creates the owner-derived successor saga at `FENCE_PARTICIPANTS`, increments generation, and emits only `FenceOrder`; after both acknowledgements, post-fence snapshots seed steps and the decision matrix runs |
| `CLOSE` | Order is in a final state (`CONFIRMED`, `REJECTED`, `CANCELLED`, or `REFUNDED`) and pre-checks suggest its final-state invariants may hold | First performs a fence-only generation increment and sends `FenceOrder` to both participants using the case as `controlOperationId`; only after both acknowledgements does it re-query participants and resolve the case if the applicable final-state invariants (I1–I4) hold. If a fence or invariant check fails, the case remains unresolved or becomes `INTENT_CONFLICT`; no business command is issued. Non-final orders must use an owner-derived saga via `ASSIGN_INTENT`/handoff, never `CLOSE` |

No operator action can move an order into a state owned by a different saga type except through the ownership transfers of §5.2.2, and none can produce `CONFIRMED` except through `PLACEMENT` cell `PC×RC` with all its conditions.

#### 6.8.6 Invariant sweep

A scheduled job (`FOR UPDATE SKIP LOCKED` batches over orders without an active saga; participant queries outside transactions) checks I1–I4 for final orders:
- `CANCELLED` violating I2 → `CANCELLATION` repair saga (`INVARIANT_REPAIR`), order unchanged.
- `REFUNDED` violating I4 → `REFUND` repair saga (`INVARIANT_REPAIR`), order unchanged.
- `CONFIRMED` violating I1 or `REJECTED` violating I3 → case `INVARIANT_VIOLATION` (`AWAITING_OPERATOR`) referencing the last `COMPLETED` saga; no automatic action, because neither confirming nor cancelling can be inferred safely.
- Every violation increments `payment_order_mismatches` (gauge, alert when > 0).

#### 6.8.7 Concurrency, Idempotency and Restart Recovery

| Concern | Mechanism |
|---|---|
| Per-order serialization | Every saga-control transaction locks the order row first; fixed lock order order → saga → step → case. Participant commands and fences lock the same per-order fence row before state mutation |
| Single controller | Partial unique index on active sagas; conditional status updates with `version`; handoff script §6.2.6 |
| Command idempotency | `(orderId, sagaGeneration, command type, operation key)` at participants + `processed_message` dedup; stale generations rejected |
| Reply idempotency | Applied only for active `sagaId` + matching `sagaGeneration` + `IN_FLIGHT` `step` (F17, F27) |
| Handoff / refund / close idempotency | Late triggers after a handoff are no-ops (F31); refund API keyed by `Idempotency-Key` (F32); fence-only `CLOSE` is idempotent by `caseId` and reuses its recorded generation |
| One case per order | Partial unique index on unresolved cases |
| Duplicate reconciliation | Conditional claim + version re-check at apply (F26) |
| Corrupted intent | Fail closed, creation guard, quarantine (§6.8.8, F28, F34) |
| Restart recovery | All state persisted; outbox re-publishes; scheduler rescans `IN_FLIGHT` steps past `step_deadline_at`, `RUNNING` sagas past `window_deadline_at`, `OPEN` cases past `next_attempt_at`, and `CLAIMED` cases past `claim_expires_at`; saga fence steps and fence-only `CLOSE` case steps are reissued idempotently until both participant generations are confirmed (F19, F25, F38) |
| Operator intervention | ADMIN-only, `Idempotency-Key`, same claim/validate/observe/apply path, audited, guarded by §6.8.4–§6.8.5 |

#### 6.8.8 Quarantine of a Corrupted Saga

Applies when a saga's intent fails validation (F28) or its row or status cannot be read or interpreted (F34). **No payment or inventory command is ever derived from such a saga.**

**Fail-closed rules (automatic):**
1. Any component that cannot load or validate a saga issues no **new** command from that saga and applies no reply to Order state. Replies are acknowledged and recorded only as observations. Already-published commands cannot be recalled from RabbitMQ and may still execute at their participant's currently accepted generation until that participant receives a higher-generation fence. Such effects remain covered by the unresolved, alerted case; `ASSIGN_INTENT` must fence both participants and use their post-fence snapshots before deriving any compensation. No claim is made that quarantine instantaneously cancels in-flight broker messages.
2. In one short transaction (order row locked) it opens a case `INTENT_UNAVAILABLE` (`AWAITING_OPERATOR`) with `saga_id` if the row is identifiable, and, if the raw `status` is `RUNNING`, sets it to `SUSPENDED` with a status-only SQL update that does not load the domain model. Scheduler and reply handlers skip every order with an unresolved `INTENT_UNAVAILABLE` case.
3. **Creation guard:** before inserting any saga, the creating transaction (order row locked) reads the raw `status` of every saga of the order with SQL. Creation proceeds only if each status is `COMPLETED`, `HANDED_OFF`, or `QUARANTINED`. Any other value, and any value the application cannot interpret, counts as **active** and blocks creation. The partial unique index on `RUNNING`/`SUSPENDED` is the database backstop.

**Operator procedure (`QUARANTINE_SAGA`, then `ASSIGN_INTENT` or `CLOSE`):**
1. The operator claims the case (`AWAITING_OPERATOR → CLAIMED`) through the normal action endpoint (ADMIN, `Idempotency-Key`, mandatory `note`).
2. **Snapshot:** in one transaction, with the order row locked, the raw saga row (all columns as text) and all its `saga_step` rows are copied into `saga_quarantine`, together with the observed `version`.
3. **Quarantine:** `UPDATE saga_instance SET status = 'QUARANTINED', version = version + 1 WHERE id = :sagaId AND version = :snapshotVersion` must affect exactly one row; otherwise the transaction aborts and the operator repeats from step 2. Nothing else changes: immutable columns, steps, and history stay in place, and the order state is not touched. The case returns to `AWAITING_OPERATOR` with the quarantine recorded in `reconciliation_case_event`.
4. **Observe:** participants are queried as in §6.8.2 step 3 for operator visibility only. These pre-fence observations are advisory and may become stale while already-published commands finish; the authoritative snapshots are the `OrderFenced` replies received after the new generation is accepted by both participants.
5. **Assign intent.** The new saga's type comes from the **order state's owner** (§5.2.1), which is held in the order row and protected by the state machine, never from the quarantined row. In one audited transaction, increment `orders.saga_generation`, create the new saga at `FENCE_PARTICIPANTS` with the new generation, preserve the quarantined predecessor, and resolve the `INTENT_UNAVAILABLE` case with resolution `ASSIGN_INTENT`. The new saga emits only the two `FenceOrder` commands. After both fence acknowledgements, their authoritative snapshots seed the business steps (`OBSERVED` outcomes where appropriate), then the new saga's decision matrix is applied. If fencing or observation conflicts, open a new `INTENT_CONFLICT` case; never infer participant state from the corrupt predecessor.

| Order state | `ASSIGN_INTENT` creates | Order change at creation | Then |
|---|---|---|---|
| `PENDING`, `INVENTORY_RESERVED`, `PAYMENT_AUTHORIZED`, `INVENTORY_COMMITTED` | `CANCELLATION` (`OPERATOR_ASSIGNED`, predecessor = quarantined `PLACEMENT`) | → `CANCELLING` (handoff from a quarantined placement, §5.2.2); increment generation and fence both participants | After both fences, apply `CANCELLATION` matrix; ends `CANCELLED`. A placement with corrupted intent is never resumed and never confirmed |
| `CANCELLING`, `CANCELLED` | `CANCELLATION` (`OPERATOR_ASSIGNED`) | For `CANCELLING`: none; increment generation and fence both participants. For `CANCELLED`: `ASSIGN_INTENT` creates a repair saga; alternatively `CLOSE` may be used only after a fence-only increment and post-fence I2 verification | For `CANCELLING`, after both fences apply `CANCELLATION` matrix; for `CANCELLED`, apply repair matrix or close only when I2 holds |
| `REFUND_PENDING`, `REFUNDED` | `REFUND` (`OPERATOR_ASSIGNED`) | For `REFUND_PENDING`: increment generation and fence both participants. For `REFUNDED`: `ASSIGN_INTENT` creates a repair saga; alternatively `CLOSE` may be used only after a fence-only increment and post-fence I4 verification | For `REFUND_PENDING`, after both fences apply `REFUND` matrix; for `REFUNDED`, apply repair matrix or close only when I4 holds |
| `CONFIRMED`, `REJECTED` | Nothing | None | `CLOSE` only after a fence-only generation increment is acknowledged by both participants and fresh post-fence queries prove I1 (resp. I3); otherwise the case stays open for external correction. A `CONFIRMED` order closed this way may later be refunded (the refund-succession predecessor is the quarantined `PLACEMENT` plus the `CLOSE` record) |

**If the saga row cannot be read at all** (storage-level corruption): the creation guard cannot confirm a final status, so the order stays frozen: no automatic action, alert active, `reconciliationRequired: true`. Recovery follows the database-recovery runbook (point-in-time restore or DBA repair through an audited migration). Then the procedure above starts at step 1. Payment and inventory are never touched while the order is frozen.

### 6.9 Cancellation and Refund Sagas

**`CANCELLATION`** — starts with `FENCE_PARTICIPANTS`; business steps are derived only from the two authoritative post-fence participant snapshots (§6.2.5), both at the new generation. Completion requires every step `SUCCEEDED` or `NOT_REQUIRED` **and** the I2 sets; then order `CANCELLED` and `OrderCancelled(fundsReturnedBy = NONE | VOID | REFUND)`. `PaymentVoidRejected(ALREADY_CAPTURED)` switches the payment step to `REFUND_PAYMENT` inside the same saga (F13); the order remains `CANCELLING` until `PaymentRefunded`.

**`REFUND`** — created only by refund succession (§5.2.2), repair, or audited operator assignment. It first completes `FENCE_PARTICIPANTS`; then steps `REFUND_PAYMENT` and `RESTOCK_INVENTORY` are derived/executed at the new generation; when both succeed, order `REFUNDED` and `OrderRefunded`. Failures follow F14, F15, F23, F29.

**Cross-workflow guarantees** (domain model, DB constraints, and tests):

| Transition | Possible? | Why |
|---|---|---|
| `PLACEMENT` → `CONFIRMED` | Yes | `PaymentCaptured` in `INVENTORY_COMMITTED`, or reconciliation cell `PC×RC` |
| `PLACEMENT` → `CANCELLATION` | Yes | Handoff only, before `CONFIRMED`; the new generation fences both participants and establishes commit/capture outcomes before compensation |
| `CONFIRMED` → `REFUND` | Yes | Refund succession only |
| `CANCELLATION` → `CONFIRMED` / `REFUND_PENDING` / `REFUNDED` | **No** | Not in owned set; no matrix cell; I7 |
| `REFUND` → `CONFIRMED` / `CANCELLING` / `CANCELLED` | **No** | Not in owned set; no matrix cell; I7 |
| `CANCELLATION`/`REFUND` → `PLACEMENT` | **No** | Succession table (§6.2.2); DB check |
| Final order state → any other state | **No** (except `CONFIRMED → REFUND_PENDING`) | Repairs leave order state unchanged |

---

## 7. Messaging Design

### 7.1 Topology

- Exchanges (topic, durable): `commerce.commands`, `commerce.replies`, `commerce.events`, plus a dead-letter exchange `commerce.dlx`, which is also a durable topic exchange.
- Routing keys: `<service>.<message>` e.g. `inventory.reserve`, `inventory.fence`, `payment.fence`, `order.confirmed`.
- One durable queue per consumer per purpose, e.g. `inventory.commands.q`, `order.replies.q`, `notification.events.q`; each with a DLQ `<queue>.dlq`.
- Durable quorum queues, declared centrally with their retry and dead-letter policies (§7.4, §7.5).
- Publisher confirms + mandatory flag in the outbox relay; manual consumer acks after the local transaction commits.
- Each service connects with its **own RabbitMQ user** whose permissions are restricted to the exchanges/queues and routing keys it needs (§9.2).

**Publisher authorization matrix (mandatory):**

| Publisher identity | Permitted command/reply/event routing keys | Explicitly forbidden |
|---|---|---|
| `order-service` | `inventory.reserve`, `inventory.commit`, `inventory.release`, `inventory.restock`, `inventory.fence`; `payment.authorize`, `payment.capture`, `payment.void`, `payment.refund`, `payment.fence` | Any other service's fence or command namespace |
| `inventory-service` | `order.inventory-*` replies/events; inventory-owned events | `inventory.fence`, `payment.fence`, and all participant business-command keys |
| `payment-service` | `order.payment-*` replies/events; payment-owned events | `inventory.fence`, `payment.fence`, and all participant business-command keys |
| `catalog-service` | Catalog product-event keys | All fence and saga-command keys |
| `identity-service` | Identity-owned event keys | All fence and saga-command keys |
| `notification-service` | No saga-command or fence publishing; only explicitly documented notification acknowledgements if introduced | All fence and saga-command keys |

RabbitMQ topic-exchange write permissions must enforce the routing-key restrictions for each service user (not merely exchange-level write access). Read permissions are limited to that service's consumer queues; configure permissions are limited to its owned queues/exchanges. Only `order-service` may publish to `inventory.fence` and `payment.fence`. Inventory and Payment accept a `FenceOrder` only from delivery on their configured command queue with the broker identity/ACL boundary established by the dedicated Order publisher credentials; they must not authorize it from the envelope's `producer` string or any client-controlled header. The three services use separate RabbitMQ credentials; credentials are not shared. Unauthorized-publisher tests must prove that a non-Order service cannot publish either fence routing key and cannot advance either participant generation. Broker authentication/authorization failures are security failures, not retryable business outcomes.

### 7.2 Message Envelope (`platform/common-events`)

```json
{
  "messageId": "0193a1b2-7c4d-7e8f-9a0b-1c2d3e4f5a6b",
  "messageType": "InventoryReserved",
  "schemaVersion": 1,
  "occurredAt": "2026-01-01T00:00:00Z",
  "producer": "inventory-service",
  "correlationId": "0193a1b2-6a00-7b11-8c22-3d4e5f6a7b8c",
  "causationId": "0193a1b2-7000-7a99-8b88-9c7d6e5f4a3b",
  "aggregateType": "Order",
  "aggregateId": "0193a1b2-6a00-7b11-8c22-3d4e5f6a7b8c",
  "traceparent": "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
  "payload": {
    "orderId": "0193a1b2-6a00-7b11-8c22-3d4e5f6a7b8c",
    "sagaId": "0193a1b2-6a10-7b12-8c23-3d4e5f6a7b8d",
    "step": "RESERVE_INVENTORY",
    "sagaGeneration": 1,
    "reservationId": "0193a1b2-7d00-7c01-9d02-4e5f6a7b8c9d",
    "leaseExpiresAt": "2026-01-01T00:10:00Z",
    "lines": [
      { "sku": "SKU-1001", "quantity": 2 }
    ]
  }
}
```

| Field | Meaning |
|---|---|
| `messageId` | Unique per message; message-level idempotency key for consumers |
| `messageType` / `schemaVersion` | Contract identity and version |
| `occurredAt` | UTC timestamp of the state change |
| `producer` | Publishing service |
| `correlationId` | Business flow id (equals `orderId` for saga flows) |
| `causationId` | `messageId` of the message that caused this one |
| `aggregateType` / `aggregateId` | Aggregate the message concerns |
| `traceparent` | W3C trace context (also sent as an AMQP header) |
| `payload` | Message-specific body; saga commands and replies always include `orderId`, `sagaId`, `step`, and `sagaGeneration` (§6.3) |

- Contracts are versioned; changes are **additive only** within a version. Breaking changes require a new `schemaVersion` and a period where consumers accept both.
- An event catalogue (`docs/events.md`) lists every message, producer, consumers, and payload schema.

### 7.3 Transactional Outbox

- Table `outbox_message(id, aggregate_type, aggregate_id, message_type, exchange, routing_key, payload jsonb, headers jsonb, created_at, published_at, attempts, last_error, claim_token, claimed_by, claim_expires_at, next_attempt_at)` in each publishing service's database. Claim fields are nullable when a row is unclaimed; persisted claim deadlines use database time (§6.7.1).
- Business code writes outbox rows in the same transaction as state changes. The relay uses three strictly separate stages; **no database transaction or row lock remains open during broker I/O**:
  1. **Claim transaction:** select eligible unpublished rows in deterministic order using `FOR UPDATE SKIP LOCKED`; assign a fresh `claim_token`, `claimed_by`, and `claim_expires_at = now() + claim-ttl` using database time; commit. A claim is a lease, not a lock held during publication.
  2. **Publish outside a database transaction:** publish the claimed messages with publisher confirms and the mandatory flag. Do not hold a JDBC connection, transaction, or row lock while waiting for RabbitMQ.
  3. **Completion transaction:** after a positive publisher confirm, update `published_at` and clear claim fields only where the row ID and `claim_token` still match. On a nack/return or definite publish failure, record the error/attempt and set `next_attempt_at` with bounded backoff, clearing the claim. On an ambiguous connection loss, leave the claim to expire (or release it only when the relay can prove the message was not accepted); the next relay may republish it.
- Crash recovery: (a) crash after claim but before publish → claim expires and row is reclaimed; (b) crash during/after publish before the confirm is observed → row is retried after claim expiry, so duplicate delivery is possible and consumers must be idempotent; (c) confirm observed but crash before completion transaction → row is retried and may be delivered twice; (d) crash after completion commit → row is not republished. A stale relay cannot complete or clear a newer claim because completion is conditional on `claim_token`.
- Per-aggregate ordering: a relay must not publish a later unpublished row for an aggregate while an earlier row for that aggregate is still unpublished or actively claimed; implement this in the claim query/partitioning strategy and test it with multiple relay instances. Consumers must not assume global ordering.
- Guarantees: at-least-once delivery, with duplicates expected in ambiguous failure windows; effectively-once business effects depend on consumer deduplication and stable operation-key idempotency.
- Published rows are purged by a retention job (e.g., older than 7 days).
- CDC (Debezium) is out of scope for memory reasons; may be noted as an alternative in an ADR.

### 7.4 Retries & Dead-Lettering

Retries and dead-lettering are performed **by the broker**, never by an application republishing a message. No application identity has write permission on `commerce.dlx` or any queue (§7.1, §9.2); parking and redelivery are driven only by the consumer's settlement of the delivery. The broker configuration below is applied centrally by the per-queue policies of §7.5.

- Consumer failures are classified as **transient** (DB/broker unavailability, optimistic lock conflicts, timeouts) or **permanent** (validation/deserialization errors, unknown message types, contract-version mismatch).
- Settlement rules (manual acknowledgement mode, after the local transaction outcome is known):
  - **Success:** `basic.ack` after the local transaction commits.
  - **Transient:** `basic.reject` with `requeue=true`. This increments the broker-side `delivery-count`; the broker withholds the message for `delay = min(delayed-retry-min × delivery-count, delayed-retry-max)` and then redelivers it. Other messages in the queue continue to be delivered meanwhile.
  - **Permanent:** `basic.reject` with `requeue=false`. The broker dead-letters immediately (`x-death` reason `rejected`).
  - `basic.nack` with `requeue=true` is **prohibited** for failure handling: since RabbitMQ 4.3 it does not increment `delivery-count`, so it never reaches the delivery limit. The shared consumer support in `common-messaging` must settle failures with `basic.reject` explicitly; framework defaults that requeue via `basic.nack` must not be used. (As a safeguard, `delayed-retry-type=all` still delays a nack-requeued message by the minimum delay, so a misbehaving consumer cannot hot-loop.)
  - A consumer crash or connection loss with unacknowledged deliveries also increments `delivery-count`, so a message that repeatedly crashes its consumer is eventually dead-lettered.
- **Bounds (local defaults, §7.5 policies):** `delivery-limit = 4` (exactly 5 deliveries, i.e. 4 delayed retries; verified by gate G1, ADR-0003), `delayed-retry-min = 2000 ms`, `delayed-retry-max = 8000 ms`, giving retry delays of 2 s, 4 s, 6 s and 8 s (≈ 20 s in total) before the broker dead-letters the message with `x-death` reason `delivery_limit`. Backoff is **linear with a cap and without jitter** (broker-native); this is an accepted deviation from exponential backoff with jitter. Longer outages are covered by saga-level recovery, not by longer consumer retries.
- **Dead-lettering is at-least-once:** the source queue keeps a dead-lettered message until the DLQ has confirmed it, so a missing, unroutable, or full DLQ delays dead-lettering instead of losing the message. While delayed, the message is counted in the source queue's `messages_dlx` statistic (monitored, §10). After the DLQ becomes routable or has room again, release waits for the dead-letter worker's next retry cycle (cycle ≈ 180 s, releases observed 156–169 s after recovery on RabbitMQ 4.4.1, gate G3; an observation, not a guaranteed upper bound). Duplicates in a DLQ are possible; DLQ replay relies on the same consumer idempotency (§8.2).
- Redelivery after a delay reorders messages within a queue; consumers must not assume ordering (§7.3).
- Saga-level recovery (re-issue, status query, reconciliation) sits on top of consumer retries (§6.6), so a message parked in a DLQ never leaves an order silently stuck.
- DLQs are readable only by the administrative identity. An ADMIN-only replay mechanism moves DLQ messages back after a fix. Runbook: `docs/runbooks/dlq-replay.md`.
- Broker authentication/authorization failures (§7.1) are security failures and are never retried as business failures.

### 7.5 Queue Type Policy

**All queues are durable quorum queues in every environment, including a single local node.** Classic queues are not used: they offer only at-most-once dead-lettering (a message can be lost when dead-lettering fails) and no broker-enforced delivery limit, which would weaken the poison-message and retry guarantees of §7.4.

Topology is **declared centrally**, not by the services. The administrative provisioning step imports the version-controlled definitions in `infra/docker/rabbitmq/topology.json` (exchanges, queues with `x-queue-type=quorum`, bindings, policies) and then applies the per-service permissions from `infra/docker/rabbitmq/access-control.json`. Application identities have no configure permission and never declare, bind, or delete topology; `common-messaging` only verifies at startup that the queues a service consumes exist (passive declaration) and fails fast otherwise. No service hard-codes or selects a queue type.

Reliability settings are applied by **administrator-only policies** (one per main queue, one for all DLQs) rather than client queue arguments, because `dead-letter-strategy` is only available as a policy key and, for quorum queues, the policy value of `overflow` takes precedence over a queue argument. Policies can be corrected without recreating queues; the queue type itself is immutable.

| Policy key | Main queues | DLQs | Why |
|---|---|---|---|
| `dead-letter-exchange` / `dead-letter-routing-key` | `commerce.dlx` / `<queue>.dlq` | — | Broker-managed parking |
| `dead-letter-strategy` | `at-least-once` | — | No loss during dead-lettering |
| `overflow` | `reject-publish` | `reject-publish` | Required for at-least-once; full queues push back on publishers instead of dropping |
| `max-length` | 20 000 | 10 000 | Bounds per-message metadata held in memory (≥ 32 B each); overflow → publisher nack (gate G2, ADR-0003) → outbox retry (§7.3). The limit is approximate: a quorum queue accepts **one** message beyond it before refusing (observed on 4.4.1) |
| `max-length-bytes` | 32 MiB | 16 MiB | Bounds queued bytes on disk; whichever limit is hit first applies the same `reject-publish` back-pressure |
| `delivery-limit` | 4 | `-1` (disabled) | Poison-message bound (§7.4). On DLQs a limit would silently delete parked messages because they have no DLX |
| `delayed-retry-type` / `-min` / `-max` | `all` / 2000 ms / 8000 ms | — | Broker-native delayed retry (§7.4) |

**Message size is bounded.** The broker accepts messages of at most **128 KiB** (`max_message_size = 131072` in `rabbitmq.conf`); a larger publish is refused with a channel error, which is a permanent publish failure, not a retryable one. Producers therefore validate the serialized envelope size when writing the outbox row (§7.3) and fail that business transaction instead of creating an unpublishable row. With 128 KiB messages, every main queue still holds ≥ 256 and every DLQ ≥ 128 maximal messages before back-pressure. Worst-case queued bytes across all ten queues are 240 MiB of disk (5 × 32 MiB + 5 × 16 MiB); at-least-once dead-letters awaiting confirmation count toward the source queue's limits.

Required broker capabilities: RabbitMQ ≥ 4.3 (delayed retry; `basic.reject`-only delivery counting) and the `stream_queue` feature flag (at-least-once dead-lettering). The provisioning step and the messaging integration tests verify both, plus each queue's type and effective policy. Broker behaviours this design relies on but that the RabbitMQ documentation does not fully specify are listed as **verification gates G1–G7 in ADR-0003**; they stay pending until the first authorized integration-test run, and a failing gate returns the decision to the architect rather than loosening a test.

**Single-node reliability limits (local development, CI, single-node Kubernetes).** A one-member quorum queue tolerates **no** node failure and gives no availability benefit. It persists messages to disk before confirming them, but its durability is exactly that of the single data volume (`dcp-rabbitmq-data`; under Docker Desktop, a virtual disk inside the WSL2 VM). Losing or deleting that volume loses every queued and in-flight message, including messages whose outbox rows were already marked published. Such losses are not repaired by the broker; they are covered by saga deadlines, re-issue, and reconciliation (§6.6, §6.8). A multi-node deployment (Phase 10, optional) uses the same queues and policies with a group size of ≥ 3 nodes for replication.

| Aspect | Single node (local/CI) | ≥ 3 nodes (optional) |
|---|---|---|
| Survives broker restart | Yes (persisted before confirm) | Yes |
| Survives node/volume loss | **No** | Yes, while a majority of members survives |
| Dead-lettering | At-least-once | At-least-once |
| Poison messages | Delivery limit + DLQ | Same |
| Memory | WAL capped at 32 MB (`raft.wal_max_size_bytes`), container 512 MB (§13) | Per node, as tuned for that environment |
| Migration | Queue type is immutable; a type or name change requires new queues and draining/shovelling the old ones | Same |

Correctness never relies on the broker alone: outbox + idempotency + saga recovery provide at-least-once, effectively-once processing. Quorum queues with at-least-once dead-lettering remove broker-side loss paths during retry and parking; replication on ≥ 3 nodes adds availability.

---

## 8. Idempotency

### 8.1 API Idempotency

- `POST /orders`, `POST /admin/orders/{id}/refund`, and inventory adjustments require `Idempotency-Key` (UUID). Stored in `idempotency_record(key, user_id, request_hash, status, response_code, response_body, created_at, expires_at)` with unique `(user_id, key)`. For order creation, a concurrent request that loses the write-transaction claim returns the in-progress response (`409`) or the completed stored response; it never creates a second order.
- Same key + same request hash → return the stored response. Same key + different payload → `422 Unprocessable Content`. Concurrent duplicate in progress → `409 Conflict`. Request that failed before completion (e.g., F18) → key may be retried.
- Records expire after 24 h.

### 8.2 Consumer Idempotency

- Table `processed_message(consumer, message_id, processed_at)` with PK `(consumer, message_id)`, inserted **in the same transaction** as the business effect. Duplicate insert ⇒ already processed ⇒ ack and skip.
- Business-key idempotency as a second layer (§6.3): unique `orderId` on reservations and payments, `(orderId, sagaGeneration, command type, operation key)` for saga commands, unique `refundAttemptId` per payment operation, tombstones for compensations on unknown orders, and state-machine/generation guards on every transition.

---

## 9. Security

### 9.1 User Authentication & Authorization

- **AuthN:** JWT access tokens signed by Identity (RS256/EdDSA), validated at gateway and in each service via JWKS. Claims: `sub`, `roles`, `iat`, `exp`, `iss`, `aud`, `jti`.
- **AuthZ:** RBAC with method-level security (`@PreAuthorize`) plus ownership checks for customer resources.
- **Input validation:** Bean Validation on all DTOs, size limits on bodies and collections, whitelisted sort fields, strict JSON (fail on unknown properties for commands).

### 9.2 Service-to-Service Authentication (from Phase 1)

- **Identity:** each service is a registered `ServiceClient` in Identity with a unique `clientId` and a client secret supplied via environment variable (hashed at rest in `identity_db`).
- **Token issuance:** OAuth2 client credentials grant at `POST /oauth2/token`. Token claims: `sub = service:<name>`, `roles = ["SERVICE"]`, `scope` (only the scopes allowed for that client), `aud` (target service), `exp` ≈ 5 min. Example claim set:

  ```json
  {
    "iss": "http://identity-service:8081",
    "sub": "service:order-service",
    "aud": "catalog-service",
    "roles": ["SERVICE"],
    "scope": "catalog.products.read",
    "iat": 1767225600,
    "exp": 1767225900,
    "jti": "0193a1b2-8e00-7d01-8e02-5f6a7b8c9d0e"
  }
  ```

- **Client side:** a shared `common-web` HTTP client interceptor obtains, caches, and proactively refreshes service tokens; on `401` it refreshes once and retries.
- **Server side:** `/internal/**` endpoints require `ROLE_SERVICE`, the specific scope, and a matching `aud`. User tokens are rejected on internal endpoints; service tokens are rejected on user endpoints.
- **Scopes (initial):** `catalog.products.read` (order-service), `inventory.reservations.read` (order-service), `payment.payments.read` (order-service). New scopes require a spec update.
- **Network layer:** the gateway never routes `/internal/**` or `/oauth2/token`; in Compose, services share an internal network; in Kubernetes, NetworkPolicies restrict pod-to-pod traffic.
- **Messaging identity:** each service has its own RabbitMQ user with configure/write/read permissions limited to its own queues and the exchanges/routing keys it publishes to; each service has its own PostgreSQL role limited to its own database. RabbitMQ topic permissions enforce the publisher matrix in §7.1. Only the `order-service` RabbitMQ identity may publish `inventory.fence` or `payment.fence`; no participant or other service identity may publish either key. Exchange-level write permission alone is insufficient. Participants rely on broker authentication plus these topic ACLs, never the untrusted envelope `producer` field or client-controlled headers, to establish fence-publisher identity.
- **Bootstrap:** Identity is the only service that does not need a service token. Services start without Identity but internal calls fail fast (circuit breaker) until it is available.

### 9.3 Brute-Force Protection and Rate Limiting

Two separate mechanisms with different dependencies:

| Mechanism | Purpose | Store | Behaviour when Redis is unavailable |
|---|---|---|---|
| **Account lockout** (Identity) | Protect individual accounts: after 5 failed logins, exponential lockout (e.g., 1 → 30 min); reset on success | **PostgreSQL** (`failedLoginCount`, `lockedUntil` on the user row, updated atomically) | **Unaffected** — does not depend on Redis |
| **Login IP throttling** (Identity) | Slow credential stuffing across many accounts | Redis (sliding window per IP) | Falls back to a **per-instance in-memory limiter with stricter limits**; logs a warning, increments `rate_limiter_fallback_active`, raises an alert. Never disabled |
| **API rate limiting** (Gateway) | Fair use and abuse protection on all routes | Redis (token bucket per user/IP) | Auth routes: per-instance in-memory limiter with stricter limits (**fail closed to local limits, never unlimited**). Other routes: per-instance in-memory limiter with normal limits; warning + metric + alert |

Login protection therefore never silently turns off: the authoritative lockout lives in PostgreSQL, and every Redis-backed limiter has a local fallback.

### 9.4 Platform Security

- **Transport:** TLS terminated at ingress in Kubernetes phase; HTTP locally.
- **Secrets:** env vars from git-ignored `.env` locally (`.env.example` committed with placeholders); Kubernetes Secrets in Phase 10. No defaults for secrets in non-dev profiles — startup fails fast if missing.
- **Headers:** security headers at gateway (HSTS in k8s, `X-Content-Type-Options`, etc.), restrictive CORS.
- **Actuator:** only `health`, `info`, `prometheus` exposed; others disabled or ADMIN-only.
- **Supply chain:** dependency vulnerability scanning in CI; minimal, non-root container images.

---

## 10. Observability

- **Logging:** structured JSON to stdout; mandatory fields `timestamp, level, service, traceId, spanId, correlationId, logger, message`, plus business keys in MDC (`orderId`, `userId` — never PII beyond IDs).
- **Correlation:** gateway assigns `X-Correlation-Id`; propagated via HTTP headers and AMQP headers; set in MDC by `common-web`/`common-messaging`.
- **Tracing:** OpenTelemetry with W3C context propagation across HTTP **and RabbitMQ**. Export OTLP → OTel Collector → Jaeger. Sampling configurable (100% locally).
- **Metrics:** Micrometer → Prometheus. Beyond JVM/HTTP defaults:
  - `orders_created_total`, `orders_completed_total{status}`, `saga_duration_seconds`, `saga_compensations_total{reason}`, `saga_step_reissues_total{step}`
  - `reconciliation_cases_opened_total{reason,saga_type}`, `reconciliation_cases_unresolved{status}` (gauge), `reconciliation_runs_total{outcome}`, `saga_handoffs_total{trigger}`, `saga_quarantines_total`, `saga_fence_operations_total{participant,outcome}`, `saga_fence_duration_seconds`, `stale_saga_commands_rejected_total{participant}`, `participant_generation_mismatches` (gauge), `payment_order_mismatches` (gauge)
  - `inventory_reservation_failures_total{reason}`, `inventory_reservations_expired_total`
  - `outbox_pending_messages`, `outbox_publish_lag_seconds`
  - `messages_consumed_total{queue,outcome}`, `dlq_messages{queue}`, `idempotent_duplicates_total`
  - `rate_limit_rejections_total{route}`, `rate_limiter_fallback_active`, `login_lockouts_total`
  - `payment_outcomes_total{operation,status}`
- **Dashboards (Grafana, provisioned as code):** Platform overview (RED per service), Order saga funnel & reconciliation, Messaging health (queue depth, DLQ, outbox lag), Security (lockouts, rate limiting, fallback), JVM/resources.
- **Alerts (Prometheus rules):** DLQ non-empty, outbox lag > threshold, any unresolved reconciliation case (critical when `AWAITING_OPERATOR`), `payment_order_mismatches > 0`, `participant_generation_mismatches > 0`, repeated stale-command rejections, fence operation exceeding its deadline, any reservation expiry, rate-limiter fallback active, error rate > 5%, service down.
- **Health:** liveness/readiness groups; readiness includes DB and broker connectivity.

---

## 11. API Conventions

- Base path `/api/v1/...`; resources plural nouns; JSON only.
- Errors: RFC 9457 Problem Details with `type`, `title`, `status`, `detail`, `instance`, `correlationId`, and `errors[]` for validation fields.
- Pagination: `page`, `size` (max 100), `sort` (whitelisted); responses include page metadata.
- Async operations return `202 Accepted` + `Location` for polling.
- Optimistic concurrency on updates via `ETag`/`If-Match` where meaningful (catalog admin updates).
- OpenAPI spec generated per service; gateway exposes aggregated Swagger UI (internal endpoints excluded).

---

## 12. Reliability Requirements (verifiable)

| ID | Requirement |
|---|---|
| R1 | Under N concurrent orders for a SKU with stock S < N, exactly S units are reserved and `reserved ≤ onHand` always holds. |
| R2 | Duplicate delivery of any message, and re-issue of any command, produces exactly one business effect. |
| R3 | Retrying `POST /orders` with the same `Idempotency-Key` creates exactly one order. |
| R4 | Killing any service mid-saga (or mid-reconciliation) and restarting it results in the saga completing, handing over, or opening an alerted reconciliation case — never a silent non-terminal order beyond its deadline. |
| R5 | Invariants I1–I5 (§5.2.4) hold, with the final-state semantics of §5.2.3: a `CANCELLED`/`REJECTED` order holds no funds or stock (funds captured before cancellation end `REFUNDED`); a `REFUNDED` order was `CONFIRMED` and is refunded and restocked; a captured, refund-pending, or refund-failed payment on a non-confirmed order exists only while the owning saga is returning it or an alerted reconciliation case covers it. |
| R6 | RabbitMQ unavailability does not lose messages: the outbox accumulates and drains on recovery. |
| R7 | Redis unavailability degrades gracefully: catalog served from DB; account lockout keeps working (PostgreSQL); IP throttling and API rate limiting fall back to local in-memory limiters — never unlimited on auth routes. |
| R8 | Poison messages land in the DLQ after bounded retries and do not block the queue. |
| R9 | Reservation lease = pre-commit deadline + safety margin, with safety margin ≥ `required-commit-lease`; persisted deadlines use database time (§6.7.1, §6.7.2); misconfiguration prevents startup. |
| R10 | Every failure scenario F1–F39 (§6.6) has an automated test demonstrating its recovery path. |
| R11 | **Intent preservation** (I6–I8): no retry, reply, reconciliation run, or operator action can move an order into a state owned by a different saga type than its active saga, except the two ownership transfers of §5.2.2; at most one saga controls an order at any time; `CANCELLATION` and `REFUND` sagas never yield `CONFIRMED`; refund and cancellation intent (persisted `saga_type`, `trigger`, `target_outcome`) survive crashes, duplicates, and reconciliation. |
| R12 | **Stale-command safety:** for every tested interleaving, an old-generation business command either commits before a fence and is visible in the fence snapshot, or is rejected after the fence; no old-generation command can create a side effect after the successor saga has fenced both participants. A successor issues no compensation, and a fence-only `CLOSE` resolves no case, until both acknowledgements are durable. |

---

## 13. Local Infrastructure & Resource Budget (8 GB RAM)

Docker Compose with profiles: default (infra), `services`, `observability`, `mail`.

| Component | Memory limit (target) | Notes |
|---|---|---|
| PostgreSQL (single instance, 6 DBs) | 384 MB | tuned `shared_buffers` ~64–128 MB, low `max_connections` |
| RabbitMQ (management image, single node, quorum queues) | 512 MB | `vm_memory_high_watermark.absolute` 320 MiB; `raft.wal_max_size_bytes` 32 MB (§7.5). Gate G7 (ADR-0003) measured on 2026-12-06 under the 512 MB limit during the full messaging IT suite: peak 176 MiB (34 % of the limit), below the 320 MiB watermark. The load includes one main queue filled to its 32 MiB byte cap and one to its 20 000-message cap; all ten queues at their caps at once (240 MiB worst case, §7.5) is not measured |
| Valkey (Redis protocol, ADR-0001) | 64 MB | `maxmemory` 40 MB + `allkeys-lru`, no persistence |
| Each Spring service (×7) | 300–384 MB container | `-XX:MaxRAMPercentage=70`, `-Xss512k`, SerialGC or small-heap G1, `-XX:TieredStopAtLevel=1` for dev |
| OTel Collector | 64–128 MB | observability profile only |
| Prometheus | 192 MB | short retention (e.g., 2 days) |
| Grafana | 128 MB | |
| Jaeger all-in-one (in-memory) | 128–256 MB | bounded trace count |

- **Governing limit: the Docker Desktop/WSL2 VM is capped at 4 GB** (`.wslconfig` `memory=4GB`, `swap=2GB`) on the 8 GB host, leaving ~4 GB for Windows, the IDE and the browser. Every budget below is a sum of container memory **limits** (worst case, not typical use) and must fit inside 4 GB including a fixed reserve for the VM kernel, Docker daemon and page cache. Documented in README.

| Running set (containers) | Infra | Services | Observability | VM/daemon reserve | Total | Fits 4 GB? |
|---|---|---|---|---|---|---|
| Core infra only | 960 MiB | — | — | 512 MiB | 1 472 MiB | Yes |
| Core + all 7 services at 320 MB | 960 MiB | 2 240 MiB | — | 512 MiB | 3 712 MiB | Yes (≈ 380 MiB spare) |
| Core + observability + up to 5 services at 320 MB | 960 MiB | 1 600 MiB | 704 MiB | 512 MiB | 3 776 MiB | Yes |
| Core + observability + all 7 services | 960 MiB | 2 240 MiB | 704 MiB | 512 MiB | 4 416 MiB | **No** — not a supported local configuration |

- Containerised Spring services use a **320 MB** limit locally when all seven run together (the 384 MB upper bound only when fewer run). With the observability profile, at most five services run in containers; the others run from the IDE on the host or not at all. Observability limits sum to 704 MiB (OTel 128 + Prometheus 192 + Grafana 128 + Jaeger 256).
- Swap is a spike buffer, not budget: a configuration that only fits by swapping is not supported.
- Local quorum queues run on a single node (no replication, §7.5); a 3-node RabbitMQ cluster is **not** part of the local budget.
- Developers may run only the services relevant to their task and run others from the IDE.
- Hikari pools sized small (max 5 per service locally). Spring Boot lazy initialization allowed in `dev` profile only.
- Images built with layered jars / Buildpacks or a multi-stage Dockerfile on a JRE-only base image; non-root user.

---

## 14. Testing Strategy

| Layer | Scope | Tools | Location |
|---|---|---|---|
| Unit | Domain model, all three state machines (§5.2–5.4), saga decisions per reply/timeout, mappers, validators, lease/timeout config validation | JUnit 5, Mockito, AssertJ | each service, `*Test` |
| Persistence | Repositories, Flyway migrations, constraints, conditional updates, tombstones | `@DataJpaTest` + Testcontainers PostgreSQL | `*IT` |
| Messaging | Outbox relay, consumers, broker-managed delayed retry, delivery limit and at-least-once DLQ routing, effective queue type/policies, broker authorization matrix, envelope serialization | Testcontainers RabbitMQ | `*IT` |
| Security | Endpoint authz matrix, user vs service token separation, scopes/audience on `/internal/**`, lockout, refresh rotation, Redis-down login protection | Spring Security Test, REST Assured | `*IT` |
| API | Contracts, validation errors, problem details, pagination | REST Assured / MockMvc | `*IT` |
| Concurrency | Parallel reservations (R1), commit vs lease-sweeper race, concurrent idempotency keys (R3), old-generation command racing `FenceOrder` (F36), stale command after fence (F37), multi-instance outbox relay | Executors + `CountDownLatch`, real PostgreSQL | `*ConcurrencyIT` |
| Idempotency | Duplicate deliveries and re-issued commands for every command type (R2) | Testcontainers | `*IT` |
| Failure/recovery | Each scenario F1–F39 (R10), including lease expiry after authorization, capture failure, void-after-capture → refund, refund/cancellation retry exhaustion, reconciliation crash and duplicate runs, intent corruption, concurrent handoff triggers, duplicate refund requests, broker down (R6), Redis down (R7), poison message (R8), old-command-versus-fence races, stale commands after fencing, duplicate/lost fence acknowledgements, and participant generation mismatch (F36–F39) | Testcontainers pause/stop, Toxiproxy (optional) | `*FailureIT` |
| Reconciliation | Every decision-matrix cell and pre-check (§6.8.4) per saga type, atomic handoff (§6.2.6), saga- and case-status transitions (§6.2.4), intent validation (§6.8.3), operator actions and their guards (§6.8.5), claim/version races, invariant sweep with injected mismatches, lost/duplicate fence acknowledgements (F38), participant generation mismatch (F39) | Testcontainers | `*IT` |
| Intent preservation | Property-based tests (e.g., jqwik, free/OSS) generating random interleavings of replies, timeouts, crashes, reconciliation runs, fence operations, stale commands, and operator actions; assert I1–I9 and R11–R12 after every step, in particular that `REFUND`/`CANCELLATION` never reach `CONFIRMED` and no old generation causes a post-fence side effect | JUnit 5 + property-based library | `*PropertyTest` |
| End-to-end | Confirmed, rejected, payment declined, customer cancel, timeout, admin refund | REST Assured vs Docker Compose | `e2e-tests` (`-Pe2e`) |

Contract consistency between producers and consumers is enforced by sharing message DTOs from `common-events` plus serialization round-trip tests; consumer-driven contract testing (e.g., Spring Cloud Contract/Pact) is optional (ADR).

Quality gates: all tests green, JaCoCo ≥ 80% on `domain`/`application` packages, no new critical static-analysis findings.

---

## 15. CI/CD (GitHub Actions)

- **PR workflow:** checkout → set up JDK 21 (Temurin) with Maven cache → `./mvnw verify` (unit + Testcontainers ITs; Docker available on `ubuntu-latest`) → JaCoCo report → dependency vulnerability scan → Docker image build (no push).
- **Main workflow:** same verification + E2E suite against Docker Compose. Build images locally in the workflow; do not push to a hosted registry by default.
- **Optional image publishing:** GHCR publishing is disabled by default. It may be enabled only after checking current pricing/limits and receiving explicit human approval if there is any possibility of additional cost.
- **Later (Phase 10):** Helm lint/template validation, deploy to an ephemeral kind cluster for smoke tests.
- Workflows use pinned action versions, least-privilege `permissions:`, and no long-lived secrets beyond `GITHUB_TOKEN`.
- CI must not incur charges without explicit human approval (§1.3).

---

## 16. Delivery Phases

Each phase ends with a human checkpoint and a review per `CODEX_REVIEW.md`.

| Phase | Scope | Exit criteria |
|---|---|---|
| **0. Foundation** | Rename branch to `main` (with approval); Maven multi-module skeleton, BOM, Maven wrapper, formatting/static checks; `common-*` modules skeleton; Docker Compose infra (Postgres with 6 DBs + per-service roles, Redis, RabbitMQ with per-service users, centrally provisioned quorum queues and policies (§7.5)); README; ADR-0001 (versions), ADR-0002 (architecture) | `./mvnw verify` green; `docker compose up` healthy within memory budget |
| **1. Identity + Gateway** | Registration, login, refresh rotation, JWKS, RBAC; PostgreSQL account lockout + Redis IP throttling with local fallback; **service clients + client credentials + internal-endpoint security in `common-web`**; gateway routing, JWT validation, correlation IDs, rate limiting with fallback; problem-details error model | Security test matrix green (users and services); Redis-down login protection test green |
| **2. Catalog** | Product CRUD, paging, Redis caching, outbox + product events, internal batch endpoint secured by service token | Cache, outbox, and internal-auth ITs green |
| **3. Inventory** | Stock, reservations with leases, deterministic row locking, commit/release/restock, tombstones, per-order `OrderFence`, generation-fenced command handlers, lease sweeper, adjustments, internal query endpoint | **R1 concurrency test green**; commit-vs-sweeper race and stale-command/fence race tests green |
| **4. Order + Saga** | Order API with idempotency keys and monotonic `sagaGeneration`; persistent saga model (`saga_instance`, `saga_step`, `reconciliation_case`); generation-1 `PLACEMENT` saga; fence protocol contract and Order-side orchestration (Payment participant may be a contract test double until Phase 5); atomic handoff to `CANCELLATION` with generation increment and fence acknowledgements; order state machine with the ownership matrix (§5.2.1) as guards; timeouts and lease configuration with startup validation; customer cancel | R2, R3, R9, R11 green; fence contract tests green; saga unit tests cover every transition in §5.2, §6.2.2, §6.2.4, and §6.2.5; F3, F31, F35 green |
| **5. Payment + Reconciliation** | Payment participant including `PaymentOrderFence` and generation-fenced commands; authorize/capture/void/refund with `refundAttemptId`, tombstones, simulation rules, authorization TTL; generation-fenced `CANCELLATION` refund step and `REFUND` saga; reconciliation cases, job, decision tables, operator actions, invariant sweep | R5, R11, R12 green; F1–F17, F23–F30, F32–F39 tests green; property-based intent and stale-command tests green |
| **6. Notification** | Event consumers incl. operator notifications, persistence, simulated/Mailpit delivery, retry/DLQ | Duplicate event test green |
| **7. Observability** | OTel tracing across HTTP+AMQP, custom metrics, Grafana dashboards, alert rules | One trace spans gateway→order→inventory→payment; dashboards and alerts provisioned |
| **8. Resilience hardening** | Remaining failure suites (F18–F22, F36–F39), DLQ replay, runbooks (DLQ, reconciliation, outbox backlog, key rotation, generation-fence recovery), E2E suite | R4, R6, R7, R8, R10, R12 green; E2E green |
| **9. CI/CD** | GitHub Actions workflows, local image builds, scanning; optional GHCR publishing only after explicit approval | Green pipeline on `main`; no unapproved paid usage |
| **10. Kubernetes + Helm** | Helm charts (per-service + umbrella), probes, resources, config/secrets, NetworkPolicies, local kind deploy; optional multi-node RabbitMQ values (quorum group size ≥ 3, §7.5) | `helm lint` clean; smoke test on local kind |

CI may be introduced earlier (minimal build in Phase 0) at the human's discretion.

---

## 17. Documentation Deliverables

- `README.md`: overview, architecture diagram, quick start (Windows + Docker Desktop/WSL2), memory tips, demo script.
- `docs/adr/*`: key decisions (versions, outbox polling vs CDC, orchestration vs choreography, saga-generation fencing and participant command serialization, token endpoint implementation, mapping library, tracing approach, queue type policy).
- `docs/events.md`: message catalogue.
- `docs/runbooks/*`: DLQ replay, reconciliation and operator actions, saga quarantine and intent assignment, database recovery (point-in-time restore), stuck saga investigation, outbox backlog, rotating JWT keys and service client secrets.
- `http/` `.http` files for manual exploration.

---

## 18. Open Questions / Assumptions

| # | Item | Status / default assumption |
|---|---|---|
| Q1 | Spring Boot / Spring Cloud exact versions | **Resolved** — Spring Boot 4.2.0 / Spring Cloud 2026.0.0 (ADR-0001) |
| Q2 | Tracing: OTel Java agent vs Micrometer Tracing + OTel bridge | Open — default Micrometer Tracing bridge (lower memory, Boot-native) |
| Q3 | Quorum vs classic queues | **Resolved** — §7.5 |
| Q4 | Hand-written mappers vs MapStruct | **Resolved** — hand-written mappers (ADR-0004) |
| Q5 | Paid resources | **Resolved** — governed solely by the canonical Paid Resource Policy in §1.3 |
| Q6 | Partial fulfillment of orders | Resolved — not supported; reservations are all-or-nothing |
| Q7 | Token endpoint implementation (Spring Authorization Server vs minimal custom) | **Resolved** — minimal custom endpoints, client-credentials grant only (ADR-0004) |

**Q5 — Paid Resource Policy:** See §1.3. That section is the single source of truth; this question adds no separate policy.
