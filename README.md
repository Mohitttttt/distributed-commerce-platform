# Distributed Commerce & Order Management Platform

[![CI](https://github.com/Mohitttttt/distributed-commerce-platform/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/Mohitttttt/distributed-commerce-platform/actions/workflows/ci.yml)

A Java 21 / Spring Boot microservices platform for placing, cancelling and refunding orders with
**orchestrated sagas**, a **transactional outbox**, and **RabbitMQ quorum queues** with
broker-managed retry, designed to run entirely on one **8 GB laptop** (Docker capped at 4 GB).

> **Status: Phases 0–10 complete.** Phase 0: infrastructure, messaging topology and broker
> security, verified. Phase 1: the Identity service, the API gateway and service-to-service
> security. Phase 2: the Catalog service with a Valkey cache and the shared transactional
> outbox relay, publishing product events to RabbitMQ under its own broker identity. Phase 3: the
> Inventory service, the first saga participant: reservations with leases, per-order generation
> fencing, operation receipts, a lease sweeper and the shared message consumer, with the
> no-oversell guarantee (R1) and the fence races tested under real concurrency. Phase 4: the
> Order service and its saga orchestrator: idempotent order placement, a placement saga that
> fences both participants before any business command, atomic handoff to cancellation with
> compensation derived from fence snapshots, database-time deadlines and reconciliation cases.
> Phase 5: the Payment service (simulated authorize, capture, void and asynchronous refunds, all
> generation-fenced with receipts) and reconciliation. Reconciliation recovers lost replies from
> exact receipts, applies every cell of the decision matrices, and provides idempotent operator
> actions, admin refunds, an invariant sweep and a fence-only `CLOSE`. Phase 6: the Notification
> service. It turns order outcomes, registrations and reconciliation cases into one notification
> per event, delivered to a log or to Mailpit, with broker-managed retry and a DLQ. Phase 7:
> observability. One OpenTelemetry trace follows an order from the gateway through the outbox and
> RabbitMQ to inventory and payment and back. The §10 business metrics, five provisioned Grafana
> dashboards and 14 Prometheus rules complete it. Phase 8: resilience hardening. It adds a DLQ
> replay tool, seven runbooks, a failure-coverage map, and an end-to-end suite that kills services
> mid-saga. Phase 9: CI/CD on GitHub Actions: tests with coverage, Trivy scans, non-root images,
> and E2E on Compose. Phase 10: Kubernetes. Helm charts with NetworkPolicies, generated secrets
> and broker provisioning, smoke-tested on kind. Every phase is tested against real PostgreSQL,
> Valkey and RabbitMQ.

## Architecture

```mermaid
flowchart LR
    Client([Client]) --> GW[API Gateway]
    GW --> ID[Identity]
    GW --> CAT[Catalog]
    GW --> INV[Inventory]
    GW --> ORD[Order<br/>saga orchestrator]
    GW --> PAY[Payment]
    GW --> NOT[Notification]

    ORD <-- commands / replies --> MQ[(RabbitMQ<br/>quorum queues)]
    INV <-- commands / replies --> MQ
    PAY <-- commands / replies --> MQ
    CAT -- product events --> MQ
    ID -- UserRegistered --> MQ
    ORD -- order outcomes --> MQ
    MQ -- domain events --> NOT
    NOT -. SMTP, profile mail .-> MP[(Mailpit)]

    subgraph PG[PostgreSQL: one instance, six databases, one owner role each]
      DBID[(identity_db)]; DBC[(catalog_db)]; DBI[(inventory_db)]
      DBO[(order_db)]; DBP[(payment_db)]; DBN[(notification_db)]
    end
    GW --- VK[(Valkey)]
```

- **Sagas, not 2PC.** The order service orchestrates placement, cancellation and refund; every
  command carries a monotonic `sagaGeneration`, and participants reject stale ones
  ([ADR-0002](docs/adr/0002-architecture-microservices-orchestrated-sagas.md)).
- **At-least-once messaging, effectively-once processing:** transactional outbox, publisher
  confirms, idempotent consumers.
- **Broker-managed retry** ([ADR-0003](docs/adr/0003-quorum-queues-and-broker-managed-retry.md)):
  consumers only settle (`ack` / `reject`). The broker retries after 2, 4, 6 and 8 s, dead-letters
  after the 5th delivery, and never drops a dead letter (at-least-once DLX).
- **Least-privilege broker security:** one RabbitMQ user per service with anchored regex
  permissions and explicit topic permissions on every exchange; only the order service may send
  saga commands; passwords reach `rabbitmqctl` on standard input only.

### Message flow and failure handling

```mermaid
flowchart LR
    P[Producer outbox relay] -- publish + confirm --> X{{commerce.commands}}
    X --> Q[inventory.commands.q<br/>quorum, delivery-limit 4]
    Q -- deliver --> C[Consumer]
    C -- ack --> Done([done])
    C -- "reject requeue=true<br/>(transient)" --> Q
    C -- "reject requeue=false<br/>(permanent)" --> DLX{{commerce.dlx}}
    Q -- "5th delivery failed" --> DLX
    DLX --> DLQ[inventory.commands.q.dlq<br/>admin-only replay]
```

## Memory budget (verified)

| Container | Limit | Measured |
|---|---|---|
| PostgreSQL 18 | 384 MiB | 44 MiB idle |
| RabbitMQ 4.4.1 | 512 MiB | 91–101 MiB idle; **176 MiB peak** under the full messaging test suite |
| Valkey | 64 MiB | 4 MiB idle |
| **Infrastructure total** | **960 MiB** | inside the 4 GB WSL2 VM cap |

The RabbitMQ figures come from gate G7 of ADR-0003: `docker stats` sampled every ~6 s through the
whole integration run, with the test broker under the same 512 MiB limit as Compose. The load
included filling a queue to its 32 MiB byte cap and another to its 20 000-message cap. The
broker's memory watermark is 320 MiB; it was never approached.

Phase 1 integration tests run under the same limits. Peaks sampled with `docker stats` every
~2 s through the full Identity and gateway test runs: PostgreSQL **70 MiB** of 384 MiB, Valkey
**4 MiB** of 64 MiB. A local smoke run of the packaged services against the Compose stack
(register → login → `/users/me` → refresh → replayed refresh rejected, all through the gateway)
measured Identity at **325 MiB** working set (`-Xmx256m`) and the gateway at **224 MiB**
(`-Xmx192m`).

Phase 2 integration tests (gateway and Catalog, with the provisioned broker) peaked at
PostgreSQL **60 MiB**, Valkey **4 MiB** and RabbitMQ **170 MiB** of 512 MiB. In the Phase 2 smoke
run (Identity, Catalog and the gateway as packaged jars against Compose), peak working sets were
Catalog **318 MiB** (`-Xmx256m`), Identity **307 MiB** and the gateway **239 MiB**.

Phase 3 integration tests (Inventory with the provisioned broker, including the concurrency suite
with 16 threads and up to 80 concurrent orders) peaked at PostgreSQL **94 MiB** of 384 MiB and
RabbitMQ **182 MiB** of 512 MiB. The Phase 3 smoke run used packaged Identity, Catalog, Inventory
(each `-Xmx256m`) and the gateway (`-Xmx192m`) against Compose, with the infrastructure at
PostgreSQL 51 MiB, RabbitMQ 92 MiB and Valkey 8 MiB. JVM working sets were not captured reliably
in that run: Windows had trimmed the idle processes to a few MiB, so no figure is given.

Phase 4 integration tests (Order with the provisioned broker, including 30 orders each raced by
three handoff triggers and 8 concurrent requests sharing one idempotency key) peaked at
PostgreSQL **73 MiB** of 384 MiB and RabbitMQ **167 MiB** of 512 MiB (sampled every ~2 s across
the whole order-service run).

Phase 5 integration tests peaked at:
- **payment-service** (including the randomized stale-command interleavings): PostgreSQL **65 MiB**
  of 384 MiB and RabbitMQ **182 MiB** of 512 MiB;
- **order-service** (including the 18 reconciliation scenarios): PostgreSQL **74 MiB** and RabbitMQ
  **190 MiB**.

Phase 6 integration tests peaked at PostgreSQL **76 MiB** and RabbitMQ **226 MiB**
(notification-service, including five broker-delayed redeliveries of one event before it is parked
in the DLQ). Mailpit (Compose profile `mail`) is limited to 64 MiB.

Phase 7 adds the `observability` profile. Its four limits sum to the 704 MiB of §13, split
differently: Grafana 12.4.16 gets **256 MiB** (it never became ready at 128 MiB) and Jaeger
**128 MiB** (it used 12–41 MiB, with `max_traces: 5000`):

| Container | Limit | Measured (six services under test) |
|---|---|---|
| OTel Collector 0.166.0 | 128 MiB | 95 MiB |
| Jaeger 2.20.0 (in-memory) | 128 MiB | 18–41 MiB |
| Prometheus 3.16.0 (2 days / 256 MB) | 192 MiB | 53–74 MiB |
| Grafana 12.4.16 | 256 MiB | 184–224 MiB |
| **Observability total** | **704 MiB** | |

In the Phase 7 exit test, six packaged services ran on the host with
`-Xmx256m -XX:MaxMetaspaceSize=192m -XX:+UseSerialGC`. Their working sets were 91–159 MiB each,
about 0.74 GiB in total. Identity and Catalog need about 129 MB of metaspace, so a 128m cap fails
with `OutOfMemoryError: Metaspace`
([ADR-0010 §8](docs/adr/0010-observability-tracing-metrics-and-alerting.md)).

Since Phase 5, every forked test JVM is limited to `-Xmx640m` (serial GC, capped metaspace) and
Maven to `-Xmx384m` (ADR-0008 §5). Before that limit, an unbounded fork defaulted to a quarter of
host RAM and exhausted native memory on the 8 GB laptop.

### Broker behaviour verified on RabbitMQ 4.4.1 (ADR-0003 gates)

| Gate | Verified |
|---|---|
| G1 | Exactly 5 deliveries for `delivery-limit = 4`, with linear 2/4/6/8 s delays, then DLQ (`delivery_limit`) |
| G2 | Full queue → negative publisher confirm (count and byte limit); one-message overshoot observed and pinned |
| G3 | Dead letters held, not lost, while the DLQ is full or unroutable; released ~160 s after recovery |
| G4–G6 | Version and feature flags, effective policies, single Raft member, 128 KiB message cap enforced |
| G7 | Memory well inside the container limit (above) |

## Security (Phase 1)

| Concern | Implementation | Verified by |
|---|---|---|
| User tokens | RS256 JWT (15 min) with `sub`, `roles`, `iss`, `aud=dcp-api`, `jti`; JWKS with `kid` rotation | `AuthFlowIT`, `SigningKeysTest` |
| Refresh tokens | Opaque, SHA-256 at rest, 7 days of DB time; rotated on use; **reuse revokes the family** | `AuthFlowIT` |
| Account lockout | 5 failures → 1, 2, 4 … 30 min, atomic SQL on DB time; row lock makes concurrent attempts exact | `AccountLockoutIT` (12 parallel attempts → exactly 5 counted) |
| Login IP throttling | Valkey sliding window (Lua, server `TIME`); **stricter local fallback when Redis is down**, gauge `rate_limiter_fallback_active` | `LoginThrottleIT`, `RedisDownLoginProtectionIT` |
| Service identities | OAuth2 client credentials at `/oauth2/token`; BCrypt-hashed secrets; scope ↔ audience binding; 5-min tokens | `ClientCredentialsIT` |
| Token separation | User tokens rejected on `/internal/**`, service tokens rejected on user endpoints (`common-web`) | `SecurityMatrixTest` (12 token kinds × 4 endpoint kinds) |
| Edge | Gateway validates JWTs via JWKS, strips spoofable headers, sets `X-Real-IP` and `X-Correlation-Id`, never routes `/internal/**` or `/oauth2/**`, token-bucket rate limits with local fallback, 1 MB body limit, CSP/nosniff/DENY headers, allow-listed CORS | `GatewayIT`, `GatewayRedisDownIT` |
| Errors | RFC 9457 problem details with `correlationId` and `errors[]`; no internals leaked | `SecurityMatrixTest`, `GatewayIT` |

Design choices (custom token endpoints instead of Spring Authorization Server, a WebFlux gateway,
hand-written mappers) are recorded in [ADR-0004](docs/adr/0004-identity-token-endpoints-gateway-and-mapping.md).

## Catalog and the transactional outbox (Phase 2)

| Concern | Implementation | Verified by |
|---|---|---|
| Product API | Public `GET /api/v1/products` (paged, max 100 per page; filters for text, category and price range; sorting only on whitelisted fields) and `GET /api/v1/products/{id}`. Non-admins see only `ACTIVE` products. ADMIN can create, replace, merge-patch and archive (`DELETE`) | `ProductApiIT` |
| Optimistic concurrency | Every response carries `ETag`. `PUT`/`PATCH` require `If-Match`: missing → 428, stale → 412. `@Version` closes the race between check and write | `ProductApiIT`: 8 concurrent patches with one ETag → exactly one 200, seven 412 |
| Cache-aside (Valkey) | Product by id and the first three listing pages, with TTLs. Reads fill the cache with `SET NX`, so an old snapshot cannot overwrite a newer one. After commit, writes refresh the product entry and bump a listing generation. On any cache error the service reads from PostgreSQL and bypasses the cache for 5 s | `ProductCacheIT`, `CatalogRedisDownIT` (Valkey unreachable: reads, writes and readiness still OK) |
| Outbox | The event row is written in the same transaction, after the product row lock. The relay claims rows with a database-time lease (`SKIP LOCKED`, oldest unpublished row per aggregate only), publishes outside any transaction with confirms and the mandatory flag, then completes conditionally on the claim token. Failures back off; ambiguous outcomes let the lease expire. Published rows are purged after 7 days ([ADR-0005](docs/adr/0005-outbox-relay-ordering-and-unroutable-events.md)) | `OutboxRelayIT`: 4 concurrent relays → every row published once, per-aggregate order kept. Also stale claim tokens, ACL refusal and unroutable messages. `ProductEventsIT`: `ProductCreated` reaches Inventory's queue |
| Internal batch read | `GET /internal/v1/products:batch?ids=…` (up to 100 ids) needs a service token with audience `catalog-service` and scope `catalog.products.read`. Always read from PostgreSQL, never from the cache. Never routed by the gateway | `InternalBatchIT` (7 refused token kinds) |

Event contracts are listed in [`docs/events.md`](docs/events.md).

## Inventory: the first saga participant (Phase 3)

| Concern | Implementation | Verified by |
|---|---|---|
| No oversell (R1) | All lines of an order are reserved in one transaction, or none are. Stock rows are locked in SKU order (`ORDER BY sku FOR UPDATE`), and the `reserved <= on_hand` constraint backs it up in the database. An insufficient line records a `FAILED` reservation with per-line reasons and changes no stock | `InventoryConcurrencyIT`: 80 concurrent orders for 20 units → exactly 20 reserved. 60 three-line orders over 5 SKUs, lines shuffled → no deadlock, `reserved` equals the reserved lines for every SKU |
| Generation fencing | `FenceOrder` (only order-service may publish `inventory.fence`) advances a per-order generation by exactly one, idempotently per control operation. Every business command locks the same fence row first, so an old-generation command either commits before the fence (the fence snapshot shows it) or is rejected with `StaleSagaCommandRejected` and changes nothing | `InventoryConcurrencyIT`: 40 orders racing a gen-1 reserve against the gen-2 fence. `InventoryCommandsIT`: duplicate, mismatched, skipped and lowered generations. `InventoryMessagingIT`: catalog, inventory and payment users are refused `inventory.fence` by the broker |
| Commands and receipts | Reserve, commit, release (tombstone for an unknown order), restock. Each writes an immutable receipt holding the reply, stale rejections included. A re-issued command (new `messageId`, same operation identity) re-emits its own reply verbatim; another operation never inherits it. Release of committed stock is refused without a success reply ([ADR-0006](docs/adr/0006-inventory-fencing-receipts-and-consumer-settlement.md)) | `InventoryCommandsIT` (12 tests) |
| Leases | Leases are compared with PostgreSQL time only. A commit after the lease has passed expires the reservation itself. The sweeper expires due reservations in `SKIP LOCKED` batches and returns stock in global SKU order | `InventoryConcurrencyIT`: sweeper before and after a commit, a reservation locked by a commit is skipped, and 30 expired commits racing 4 sweeps return each reservation exactly once |
| Consumer (`common-messaging`) | Manual acknowledgement. The `processed_message` dedup row, the effect, the receipt and the reply outbox row commit together. Failures settle with `basic.reject` (requeue for transient, dead-letter for permanent), never `basic.nack`. A type is accepted only on its contract's routing key. A missing queue stops the service from starting | `InboxConsumerIT`: duplicates, broker-delayed retry with rollback, dead-lettering (`x-death` reason `rejected`), wrong routing key, missing queue. `InventoryMessagingIT`: a saga's commands and replies through the broker, `ProductCreated` → stock item |
| Admin and internal API | `GET /api/v1/inventory/{sku}` and `POST …/adjustments` (ADMIN, `Idempotency-Key`: same key and request replay the stored response; a different request gets 422; a correction can never take reserved stock). `GET /internal/v1/reservations?orderId=` (scope `inventory.reservations.read`) returns generation, reservation and receipts for reconciliation | `InventoryApiIT`; Phase 3 smoke run through the gateway |

## Order: the saga orchestrator (Phase 4)

| Concern | Implementation | Verified by |
|---|---|---|
| Idempotent placement (R3) | `POST /api/v1/orders` needs an `Idempotency-Key`, scoped per user. The request is validated, then priced from one Catalog batch call (service token, 2 s timeout). The order, its lines, the generation-1 saga, its fences and the key's stored response commit in one transaction. The same key and body replays the stored response (`Idempotent-Replayed: true`); a different body gets 422; a Catalog outage gets 503 with `Retry-After` and leaves the key retryable (F18) | `OrderApiIT`: replay without a second Catalog call, 8 concurrent requests with one key create one order, outage, validation, ownership (others get 404) |
| Fence first | A saga starts at `FENCE_PARTICIPANTS`. No business command is written until Inventory and Payment both acknowledge the fence at the saga's generation and control operation. A rejected or mismatched fence suspends the saga and opens an `INTENT_CONFLICT` case for an operator | `PlacementSagaIT`, `CancellationSagaIT` |
| Handoff (R11, F31) | One transaction, under the order-row lock: the placement becomes `HANDED_OFF`, the generation increments (append-only history), the order becomes `CANCELLING`, and a `CANCELLATION` saga starts with only the two new fences. A partial unique index allows one active saga per order; a trigger keeps intent immutable and final statuses final | `CancellationSagaIT`: 30 orders each raced by customer cancel, `PaymentDeclined` and the pre-commit deadline → exactly one cancellation each; direct SQL against the guards is refused |
| Compensation | Derived after both fences, from the predecessor's steps **and** the fence snapshots, so effects the placement never saw are undone too (F36): release or restock, void or refund. A void of captured funds becomes a refund in the same cancellation. `CANCELLED` only when every compensation succeeded | `CancellationSagaIT`, `TimingsAndCompensationTest` |
| Deadlines (R9, F35) | Database time only. The reservation lease is `created_at + pre-commit-deadline + safety-margin`. A lost reply re-issues the same command (same operation key). An exhausted reserve or authorize hands off; an exhausted fence, commit or capture opens `OUTCOME_UNRESOLVED` and is never guessed. `PaymentAuthorized` with less lease than `required-commit-lease` hands off instead of committing. Timing rules that could break an invariant stop the service at startup | `SagaRulesTest`, `TimingsAndCompensationTest` (152 s threshold at −1 s / = / +1 s), `PlacementSagaIT`, `CancellationSagaIT` |
| Stale and duplicate replies (R2, F17, F27) | A reply advances the saga only if its saga, generation and in-flight step all match. Anything else is stored as a participant observation and changes nothing | `PlacementSagaIT`; `OrderMessagingIT`: a duplicate delivery has one effect |
| Messaging | Commands to `inventory.*` and `payment.*`, events `order.confirmed / rejected / cancelled / refunded / reconciliation-required`, all through the outbox. Inventory and Payment both send `OrderFenced`; the consumer selects the handler by routing key ([ADR-0007](docs/adr/0007-order-saga-orchestration-handoff-and-deadlines.md)) | `OrderMessagingIT`: participant doubles under their own broker identities drive an order to `CONFIRMED`, and `OrderConfirmed` reaches `notification.events.q`; `InboxHandlersTest` |

The state machines (§5.2, §6.2.4, §6.2.5) and the handoff-trigger table are tested exhaustively:
every (from, to, actor) combination is either the specified transition or refused (ADR-0007 lists
the deviations).

## Payment and reconciliation (Phase 5)

| Concern | Implementation | Verified by |
|---|---|---|
| Payment lifecycle | One payment per order: authorize (with a 7-day window and expiry sweep), capture, void (leaves a tombstone if the order is unknown, so a late authorize is declined), refund. Refunds are asynchronous; each `refundAttemptId` is one durable attempt; a pending refund is resumed, never duplicated. Deterministic simulation rules decline or fail specific amounts | `PaymentCommandsIT`, `PaymentRulesTest`, `FailureInjectorTest` |
| Fencing at Payment (R2) | Commands are checked against the order's accepted generation before any lookup. A stale command gets `StaleSagaCommandRejected` and changes nothing. Every effect writes an operation receipt. A pending refund whose order is fenced past it is held until the successor's `RefundPayment` adopts it, never settled for the old generation | `PaymentCommandsIT` (a capture racing the successor fence; refund completion against the fence in both lock orders); `StaleCommandInterleavingIT`: seeded-random interleavings of fences and current or superseded commands |
| Lost replies (F9, F11) | Reconciliation queries both participants through `/internal/*` with service tokens, outside any transaction. A step's outcome is accepted only from an exact receipt (generation, saga, step, operation key, command type, definitive outcome, consistent state), recorded with `outcome_source = RECONCILIATION`. A commit with no receipt is re-issued, never compensated | `ReconciliationIT` (L14, L17, L20, L21, foreign receipt) |
| Decision matrices (R5) | C0–C4 pre-checks, then every L1–L23, X1–X18 and Y1–Y10 cell, as a pure function. Only L20 can produce `CONFIRMED`; "resume" only moves forward; conflicts issue nothing | `ReconciliationMatrixTest` (every cell); `ReconciliationPropertiesTest` (over 3.8 million enumerated cases plus seeded-random sampling, ADR-0008) |
| Claims and budget (F25, F26, F30) | Conditional claim with a lease. The apply transaction re-checks order, saga and case versions. Unreachable participants trigger doubling backoff (1 m → 30 m); after 5 attempts the case moves to an operator. At most 3 cases per order per 24 h | `ReconciliationIT` |
| Operator actions | `RETRY`, `RETRY_REFUND` (new attempt id), `HANDOFF_TO_CANCELLATION`, `QUARANTINE_SAGA`, `ASSIGN_INTENT`, `CLOSE`. Each needs the ADMIN role, an `Idempotency-Key` and a note; the response is stored per (actor, key) and replayed | `ReconciliationIT` (F15, 403/400 paths) |
| Admin refund (F32, K3) | `POST /api/v1/admin/orders/{id}/refund` starts exactly one `REFUND` saga for a `CONFIRMED` order. It fences both participants, then refunds and restocks to `REFUNDED` | `ReconciliationIT` |
| Invariant sweep and `CLOSE` (R12, F38, F39) | Final orders are checked against I1–I4. A violating `CANCELLED`/`REFUNDED` order gets a repair saga, and its state never changes. A violating `CONFIRMED`/`REJECTED` order goes to an operator. `CLOSE` fences both participants with the case as control operation, re-issues lost fences, and resolves only after fresh queries prove the invariant | `ReconciliationIT`, `ReconciliationRulesTest` |

## Notification (Phase 6)

| Concern | Implementation | Verified by |
|---|---|---|
| One notification per event (exit criterion) | No database transaction is open while mail is sent. A short transaction creates the notification (`source_event_id` is unique), claims it with a lease and counts the attempt. Then the message is sent, and a second short transaction records `SENT` or the failure. The inbox row is written last, so a redelivered message is skipped; a concurrent copy finds the claim and is retried by the broker | `NotificationMessagingIT`: the same event delivered three times (twice at once, once after processing) → one notification, one `processed_message` row, one email |
| Retry with backoff, then DLQ | Transient failures (SMTP 4xx, connection errors) are rethrown, and the broker redelivers after 2, 4, 6 and 8 s. The fifth failure marks the notification `FAILED`, and the queue parks the event in `notification.events.q.dlq`. Permanent failures (SMTP 5xx, bad address) are parked at once ([ADR-0009](docs/adr/0009-notification-delivery-retry-and-recipients.md)) | `NotificationMessagingIT`: `SENT` after two 451 replies; `FAILED:1` on 550; `FAILED:5` and parked after five deliveries |
| Recipients | Identity publishes `UserRegistered` through its outbox, in the registration transaction. Notification keeps its own `recipient` table, since order events carry only `customerId`. A customer without a known address is notified in-app. Reconciliation cases go to the operator address | `IdentityMessagingIT` (one event per account, routed to `notification.events.q`); `NotificationMessagingIT` |
| Delivery | `log` by default (structured, address masked). Profile `mail` uses a small JDK-socket SMTP client to Mailpit; no mail library is added. Addresses outside a strict pattern are refused, and CR/LF are stripped from headers | `SmtpNotifierTest` against an in-process SMTP catcher (dot-stuffing, 4xx/5xx mapping, injection attempts) |
| API and permissions | `GET /api/v1/notifications` returns the caller's own notifications (user tokens only), routed by the gateway. The broker lets only order-service publish order events and only identity-service publish `identity.user-registered`; notification publishes nothing | `NotificationApiIT`, `GatewayIT`, `NotificationMessagingIT` (every other producer refused) |

## Observability (Phase 7)

| Concern | Implementation | Verified by |
|---|---|---|
| One trace across HTTP and RabbitMQ (exit criterion) | Micrometer Tracing on the OpenTelemetry bridge, with no agent. The outbox stores the request's `traceparent` with the row. The relay publishes under a `PRODUCER` span continued from it, and the inbox consumes under a `CONSUMER` span, so asynchronous saga steps stay in the request's trace ([ADR-0010](docs/adr/0010-observability-tracing-metrics-and-alerting.md)) | `MessageTracingIT`. The 2026-12-08 exit test placed an order through the gateway; Jaeger holds one 45-span trace across gateway, catalog, order, inventory and payment, with every saga step as a publish/receive pair |
| Metrics | The §10 names: saga, fence, reconciliation, outbox lag, consumed and duplicate messages, rate limiting, payment outcomes. `dlq_messages` is a recording rule over the broker's own metrics | `OutboxGaugesIT`, service ITs reading the renamed meters |
| Dashboards and alerts as code | Five Grafana dashboards and Prometheus and Jaeger data sources, all provisioned. 14 Prometheus rules: DLQ, outbox lag, unresolved and operator cases, mismatches, stale commands, fence deadline, reservation expiry, limiter fallback, error rate, service down | `promtool test rules` (`rules_test.yml`); the exit test loaded all five dashboards and 14 rules, and Grafana opened the trace through its Jaeger data source |
| Logs and health | One JSON object per line with `service`, `traceId`, `spanId` and `correlationId`. Readiness covers the database and broker; liveness covers the process only | Service startup and the exit test |

Jaeger is pinned to **2.20.0**: 2.21 removed the internal `/api/services` endpoint that Grafana
12.4's Jaeger data source calls (ADR-0010 §7).

## Resilience hardening (Phase 8)

| Requirement | Implementation | Verified by |
|---|---|---|
| R4: a service killed mid-saga recovers | Sagas, fences and the outbox are persistent; a restarted service resumes from the database | `ResilienceIT`: Order is hard-killed mid-placement and the order still reaches `CONFIRMED`. Payment is killed, so the saga hits its deadline, cancels, and after the restart compensates to `CANCELLED` with no stock held |
| R6: broker outage loses no events | Outbox rows stay pending while the broker is unreachable; the relay backs off and drains when it returns | `OutboxRelayIT` R6 test |
| R7, R8, R10, R12 and F18–F22, F36–F39 | Existing duplicate, redelivery, deadline and reconciliation suites | [`docs/failure-coverage.md`](docs/failure-coverage.md) maps each one to its tests |
| DLQ replay | `DlqReplay` moves dead-lettered messages back to the exchange and routing key recorded in their `x-death` header. It acks a message only after a publisher confirm and no mandatory return. It supports `--dry-run` and `--max`, and refuses application users | `DlqReplayIT`; wrapper `infra/docker/rabbitmq/dlq-replay.sh` |
| Runbooks | [DLQ replay](docs/runbooks/dlq-replay.md), [reconciliation and operator actions](docs/runbooks/reconciliation-and-operator-actions.md), [outbox backlog](docs/runbooks/outbox-backlog.md), [key and secret rotation](docs/runbooks/key-and-secret-rotation.md), [generation-fence recovery](docs/runbooks/generation-fence-recovery.md), [stuck saga](docs/runbooks/stuck-saga-investigation.md), [database recovery](docs/runbooks/database-recovery.md) | Each runbook links the alert that sends you there and the test that proves its procedure |

### End-to-end tests

`e2e-tests` drives the running platform only through the gateway. It covers:

- **Order outcomes:** confirmed, out of stock, declined payment, customer cancel, admin refund;
- **Idempotency (R3):** the same `Idempotency-Key` returns the same order;
- **Kill and restart (R4):** the services are killed mid-saga and restarted.

The suite is opt-in (`-Pe2e`). A command template controls the services:

```bash
# against Compose (what CI runs)
docker compose -f infra/docker/docker-compose.yml --profile services up -d --build --wait
set -a; . infra/docker/.env; set +a
E2E_ADMIN_EMAIL=$IDENTITY_BOOTSTRAP_ADMIN_EMAIL E2E_ADMIN_PASSWORD=$IDENTITY_BOOTSTRAP_ADMIN_PASSWORD \
  ./mvnw -Pe2e -pl e2e-tests verify "-De2e.control=bash e2e-tests/scripts/compose-services.sh {action} {service}"

# against host JVMs (less memory than seven containers)
e2e-tests/scripts/host-services.sh start-all
./mvnw -Pe2e -pl e2e-tests verify "-De2e.control=bash e2e-tests/scripts/host-services.sh {action} {service}"
```

## CI/CD (Phase 9)

[`ci.yml`](.github/workflows/ci.yml) runs on free GitHub-hosted runners. It pushes nothing to a
registry, and its only credential is the read-only `GITHUB_TOKEN`
([ADR-0011](docs/adr/0011-ci-pipeline-and-container-images.md)).

| Job | Runs on | Checks |
|---|---|---|
| `verify` | PRs and pushes | every unit and Testcontainers test, JaCoCo coverage report |
| `scan` | PRs and pushes | Trivy: misconfigurations (Dockerfile, Helm, workflows) and committed secrets |
| `images` | PRs and pushes | builds the seven images from one Dockerfile (JRE only, uid 10001, layered), verifies they are non-root, and scans each for dependency and OS CVEs |
| `helm` | PRs and pushes | chart copies in sync with Compose, `helm lint --strict` and render of every profile |
| `kind` | `main` | all seven services on an ephemeral kind cluster, smoke-tested |
| `e2e` | `main` | the full stack in Compose and the E2E suite, including the kill and restart scenarios |

The ephemeral credentials come from `infra/ci/make-env.sh`: random passwords and a throwaway JWT
key, created per job. Every action is pinned to a commit SHA.

## Kubernetes and Helm (Phase 10)

`infra/helm/dcp-service` is one service chart, aliased seven times by the umbrella chart
`infra/helm/dcp` ([ADR-0012](docs/adr/0012-kubernetes-helm-charts.md)). Each service gets:

- a Deployment with liveness, readiness and startup probes;
- non-root, read-only containers with all capabilities dropped and seccomp on;
- resources sized for each JVM;
- an optional HPA and PDB.

The umbrella chart adds the in-cluster stores, a namespace-wide default-deny NetworkPolicy with
explicit edges per component, and generated secrets that persist across upgrades. A per-revision
Job provisions RabbitMQ users and topology from the same files Compose uses.

| Profile | Use |
|---|---|
| `values.yaml` | everything in one cluster |
| `values-prod.yaml` | managed PostgreSQL, a 3-node RabbitMQ cluster and Valkey; 2–6 replicas with HPA and PDB; TLS ingress; external secrets; CIDR egress |
| `values-ci.yaml` | all seven services on a CI kind cluster |
| `values-local.yaml` | laptop smoke (stores, Identity, gateway) within a ~2.3 GiB Docker VM |

```bash
KIND_NODE_MEMORY=2000m infra/helm/kind-smoke.sh            # laptop: creates kind, installs, tests, deletes
infra/helm/kind-smoke.sh infra/helm/dcp/values-ci.yaml       # all seven services (16 GB machine)
```

The smoke test registers a user, logs in as the administrator, and checks JWT validation at the
gateway. It confirms Identity's outbox drains through the provisioned broker user, and that a
NetworkPolicy blocks the gateway from PostgreSQL.

## Demo

With the stack running (Compose `services` profile, or the host JVMs), this script walks one
customer through the whole flow:

```bash
infra/demo.sh        # admin from infra/docker/.env (or E2E_ADMIN_EMAIL/PASSWORD); gateway http://localhost:8080
```

It logs in as the administrator, creates two products and restocks them. Then it plays four
deterministic outcomes: an order that is **confirmed**, one **rejected** for insufficient stock, one
whose payment the simulator **declines** (666.66) so the saga compensates to `CANCELLED`, and an
administrator **refund** of the confirmed order. It prints each final state, the restored stock and
the links to follow them:

- **Jaeger** (<http://localhost:16686>): each order's single trace across gateway, order,
  inventory and payment;
- **Grafana** (<http://localhost:3000>): the saga, outbox and messaging dashboards;
- **RabbitMQ** (<http://localhost:15672>): the queues.

To see the traces and dashboards, start the `observability` profile first and the services with
`DCP_TRACING_EXPORT_ENABLED=true`. The [`http/`](http/) folder has the same calls as `.http` files
for IntelliJ or VS Code REST Client.

## Quick start (Windows + Docker Desktop/WSL2, Linux, macOS)

Prerequisites: JDK 21, Docker with Compose v2. Git Bash on Windows for the provisioning script.

```bash
# 1. Build and run all static tests
./mvnw verify -DskipITs          # Windows PowerShell: .\mvnw.cmd verify -DskipITs

# 2. Configure local secrets (git-ignored); use printable-ASCII values only
cp .env.example infra/docker/.env   # then replace every <replace-me>

# 3. Start the infrastructure (Postgres, RabbitMQ, Valkey) and provision the broker
docker compose -f infra/docker/docker-compose.yml up -d
infra/docker/rabbitmq/provision.sh  # idempotent: topology, policies, per-service users

# 4. Integration tests (Testcontainers, needs Docker)
./mvnw -pl services/identity-service,services/api-gateway -am verify   # Phase 1, ~2 min
./mvnw -pl services/catalog-service -am verify                         # Phase 2 (includes broker gates, ~15 min)
./mvnw -pl platform/common-messaging verify                            # outbox relay, consumer + broker gates, ~12 min
./mvnw -pl services/inventory-service -am verify                       # Phase 3 (R1, fence and sweeper races)
./mvnw -pl services/order-service -am verify                           # Phases 4-5 (saga, handoff races, reconciliation)
./mvnw -pl services/payment-service -am verify                         # Phase 5 (payment lifecycle, stale-command properties)
./mvnw -pl services/notification-service -am verify                    # Phase 6 (duplicate events, retry, DLQ)

# 5. Run Identity and the gateway locally against the Compose infrastructure
infra/scripts/generate-jwt-keys.sh ../dcp-keys   # prints JWT_SIGNING_KEY_PATH/ID for the .env
set -a; . infra/docker/.env; set +a
IDENTITY_DB_URL=jdbc:postgresql://localhost:5432/identity_db ./mvnw -pl services/identity-service spring-boot:run
IDENTITY_SERVICE_URL=http://localhost:8081 IDENTITY_ISSUER=http://identity-service:8081   IDENTITY_JWKS_URI=http://localhost:8081/.well-known/jwks.json ./mvnw -pl services/api-gateway spring-boot:run

# 6. Run Catalog (port 8082; publishes as catalog-service; add CATALOG_SERVICE_URL=http://localhost:8082 to the gateway)
CATALOG_DB_URL=jdbc:postgresql://localhost:5432/catalog_db VALKEY_HOST=localhost   IDENTITY_JWKS_URI=http://localhost:8081/.well-known/jwks.json ./mvnw -pl services/catalog-service spring-boot:run

# 7. Run Inventory (port 8083; consumes inventory.commands.q/inventory.events.q as inventory-service;
#    add INVENTORY_SERVICE_URL=http://localhost:8083 to the gateway)
INVENTORY_DB_URL=jdbc:postgresql://localhost:5432/inventory_db   IDENTITY_JWKS_URI=http://localhost:8081/.well-known/jwks.json ./mvnw -pl services/inventory-service spring-boot:run

# 8. Observability: OTel Collector, Jaeger (http://localhost:16686), Prometheus (:9090), Grafana (:3000)
docker compose -f infra/docker/docker-compose.yml --profile observability up -d
#    then start services with DCP_TRACING_EXPORT_ENABLED=true

# 9. Stop (keeps data volumes)
docker compose -f infra/docker/docker-compose.yml --profile observability down
```

If another project already uses host port 5432 or 6379, publish ours elsewhere and point the
services at it:

```bash
DCP_POSTGRES_HOST_PORT=15432 DCP_VALKEY_HOST_PORT=16379 docker compose -f infra/docker/docker-compose.yml up -d
# services: *_DB_URL=jdbc:postgresql://localhost:15432/<service>_db  VALKEY_PORT=16379
```

**Memory tips (8 GB hosts).** Set `memory=4GB` in `%UserProfile%\.wslconfig` so the Docker VM
cannot starve Windows. Run the infrastructure alone (about 1 GB) while developing; see
`PROJECT_SPEC.md` §13 for which service sets fit together.

## Repository layout

```
platform/   common-events, common-messaging, common-web, common-test, platform-bom
services/   api-gateway, identity, catalog, inventory, order, payment, notification
infra/docker/   Compose stack, Postgres init, RabbitMQ conf/topology/ACL/provisioning,
                observability/ (collector, Jaeger, Prometheus rules, Grafana provisioning)
infra/docker/service/  the one Dockerfile for every service
infra/helm/     service chart, umbrella chart and values profiles, kind smoke test
infra/ci/       ephemeral CI secrets; .github/workflows/ci.yml: the pipeline
infra/scripts/  JWT signing-key generation (keys are written outside the repository)
e2e-tests/      end-to-end suite through the gateway (-Pe2e) and service-control scripts
http/           .http request collections for manual exploration
docs/adr/   architecture decision records; docs/events.md: message catalogue;
docs/runbooks/  operations; docs/failure-coverage.md: failure cases mapped to tests
```

## Documentation

- [`PROJECT_SPEC.md`](PROJECT_SPEC.md): full specification and delivery phases
- [ADR-0001](docs/adr/0001-technology-versions-and-dependency-management.md) versions,
  [ADR-0002](docs/adr/0002-architecture-microservices-orchestrated-sagas.md) architecture,
  [ADR-0003](docs/adr/0003-quorum-queues-and-broker-managed-retry.md) messaging,
  [ADR-0004](docs/adr/0004-identity-token-endpoints-gateway-and-mapping.md) identity, gateway and mapping,
  [ADR-0005](docs/adr/0005-outbox-relay-ordering-and-unroutable-events.md) outbox relay,
  [ADR-0006](docs/adr/0006-inventory-fencing-receipts-and-consumer-settlement.md) inventory fencing, receipts and consumer settlement,
  [ADR-0007](docs/adr/0007-order-saga-orchestration-handoff-and-deadlines.md) order saga, handoff and deadlines,
  [ADR-0008](docs/adr/0008-payment-reconciliation-and-property-tests.md) payment and reconciliation,
  [ADR-0009](docs/adr/0009-notification-delivery-retry-and-recipients.md) notification delivery,
  [ADR-0010](docs/adr/0010-observability-tracing-metrics-and-alerting.md) observability,
  [ADR-0011](docs/adr/0011-ci-pipeline-and-container-images.md) CI and images,
  [ADR-0012](docs/adr/0012-kubernetes-helm-charts.md) Kubernetes and Helm
- [`docs/events.md`](docs/events.md): message catalogue
- [`docs/runbooks/`](docs/runbooks/): DLQ replay, reconciliation and operator actions, outbox
  backlog, key and secret rotation, generation-fence recovery, stuck sagas, database recovery
- [`docs/failure-coverage.md`](docs/failure-coverage.md): every failure case (F*, R*) and its test
