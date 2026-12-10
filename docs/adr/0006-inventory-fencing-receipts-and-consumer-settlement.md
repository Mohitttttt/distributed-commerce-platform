# ADR-0006: Inventory fencing, operation receipts, lock order and consumer settlement

- **Status:** Accepted (Phase 3, 2026-12-06; implements `PROJECT_SPEC.md` §4.4, §6.3, §7.4, §8.2
  in `inventory-service` and `common-messaging`)
- **Scope:** `inventory-service`; the consumer support in `common-messaging` (all consuming services)

## Context

Phase 3 delivers the first saga participant. The specification fixes the protocol: fences,
generation checks, receipts, the reservation algorithm and broker-managed retry. It leaves these
implementation choices open:

1. how a consumer settles deliveries and decides whether to trust a message's type;
2. how the locks of fences, reservations, the sweeper and adjustments are ordered;
3. how a re-issued command (new `messageId`, same `operationKey`) re-emits "the recorded outcome";
4. what Inventory replies when a compensation contradicts the reservation (release of committed
   stock, restock of stock never committed). The broker permits no dedicated reply for this;
5. how the lease sweeper and a commit interact.

## Decision

### 1. Consumer support (`com.dcp.messaging.inbox`)

- A Spring AMQP container in **manual acknowledgement** mode. It checks its queues passively at
  start (`missingQueuesFatal`), so a service whose queue is missing does not start. It never
  declares topology.
- Each delivery runs in one database transaction that holds:
  - the `processed_message (consumer, message_id)` insert (`ON CONFLICT DO NOTHING`);
  - the handler's effect, its receipt and its reply outbox row.

  A duplicate insert means the message was already processed: it is acknowledged and skipped.
- Settlement happens after the outcome is known, and failures always use `basic.reject`, never
  `basic.nack`:
  - commit → `basic.ack`;
  - `PermanentMessageException`, a malformed body, an unknown type or an unsupported schema version
    → `basic.reject(requeue=false)`; the broker dead-letters it at once;
  - any other exception → `basic.reject(requeue=true)`; the broker delays the redelivery
    (2/4/6/8 s) and dead-letters it after the delivery limit (ADR-0003).
- **A message's type is trusted only on its contract's routing key.** The dispatcher requires the
  delivery's exchange and routing key to equal the registered contract's. The broker's topic
  permissions decide who may publish `inventory.fence` (only `order-service`, §7.1). So a
  `FenceOrder` envelope that arrives under any other key, for example `inventory.reserve`, is
  dead-lettered and never applied. The envelope's `producer` is never used for authorization.
- Unknown JSON properties are ignored when reading a message, because changes within a schema
  version are additive (§7.2). The HTTP API keeps rejecting them.

### 2. One lock order: fence → reservation → stock rows by SKU

| Transaction | Locks, in order |
|---|---|
| `FenceOrder` | fence row (inserted for generation 1), then updates the reservation's accepted generation |
| `Reserve` / `Commit` / `Release` / `Restock` | fence row → reservation row → stock rows sorted by SKU (`ORDER BY sku FOR UPDATE`) |
| Lease sweeper | reservation rows (`FOR UPDATE SKIP LOCKED`) → stock rows of the **whole batch** in global SKU order |
| Adjustment | one stock row |

- Every transaction takes stock rows in the same global order, so none can deadlock with another.
  `InventoryConcurrencyIT` checks this with 60 three-line orders over five SKUs, each with its lines
  shuffled.
- The sweeper changes stock in global SKU order across its batch, not reservation by reservation.
  Otherwise two sweeper instances could each hold one SKU and wait for the other's.
- The sweeper does not take the fence lock. It would have to take it after the reservation lock
  (it finds work by reservation), which inverts the order and could deadlock with a commit.
- Consequence for ordering: an `InventoryReservationExpired` written by the sweeper and a
  `StaleSagaCommandRejected` for the same order are not ordered relative to each other in the
  outbox. Both are informational, and every reply that changes saga state is written under the
  fence lock.

### 3. Receipts store the reply; re-issues replay it

- Each command records an immutable `participant_operation_receipt` keyed by
  `(orderId, sagaGeneration, sagaId, step, operationKey, commandType)` (`NULLS NOT DISTINCT`).
- The receipt stores the outcome, reason, resulting state, participant version and the **reply
  payload itself**.
- A re-issued command finds the receipt after the fence check and re-emits the stored reply as a
  new message (§6.3). The reply's content is identical, and the handler has no second code path
  that could drift.
- Replay is by **exact** receipt identity only. Another operation on an order that already has its
  one reservation is answered `InventoryReservationFailed(RESERVATION_EXISTS)` with its own
  receipt. It never inherits another operation's reply.
- Receipts and `stock_movement` are append-only. Triggers reject any `UPDATE` or `DELETE`.
- A stale command (generation below the accepted one) is replied to with
  `StaleSagaCommandRejected`, counted in `stale_saga_commands_rejected_total{participant}` (named `inventory_stale_commands` until Phase 7, renamed to the PROJECT_SPEC.md §10 name), and recorded as a receipt with
  outcome `StaleSagaCommandRejected` and reason `STALE_GENERATION`. Nothing else changes.
  - If that exact operation already has a receipt (it succeeded before the fence and is redelivered
    now), the receipt is kept (`ON CONFLICT DO NOTHING`). The rejection never overwrites or
    duplicates a definitive outcome.
  - A command with a generation *above* the accepted one is a protocol violation: commands follow
    their fence. It is rejected without a receipt, so it cannot shadow that generation once a fence
    accepts it.

### 4. Contradicting compensations are refused without a reply

- `ReleaseInventory` on a `COMMITTED` reservation, and `RestockInventory` on anything other than
  `COMMITTED`/`RESTOCKED`, change nothing.
- The broker matrix allows inventory-service only the reply keys of §6.3, and none of them means
  "refused". Replying `InventoryReleased` would claim a success that did not happen.
- So Inventory writes a receipt with outcome `REFUSED`, sends no reply, logs a warning and counts
  `inventory_commands_refused`.
- The saga's step deadline then triggers re-issue and a status query. The query shows the
  contradiction (receipt plus state), which is reconciliation check C3, `INTENT_CONFLICT` (F33).
  Re-issues hit the same receipt and stay silent.
- Compensation derivation (§6.2.5) should make this unreachable. It is a safety net, not a path.

### 5. Commit versus lease expiry

- A commit locks the reservation and compares `lease_expires_at` with the database time of its own
  transaction. A lease that has passed is expired by the commit itself: the units are returned,
  the status becomes `EXPIRED`, and the reply is `InventoryCommitFailed(RESERVATION_EXPIRED)`.
- The answer therefore depends only on database time, never on whether the sweeper has run.
- The sweeper skips reservations locked by a commit (`SKIP LOCKED`). A commit that waits for a
  reservation the sweeper holds sees `EXPIRED` once it gets the lock.
- `InventoryConcurrencyIT` runs 30 expired commits against 4 concurrent sweeps. Each reservation
  ends `EXPIRED`, with exactly one `EXPIRE` movement, and every commit fails with
  `RESERVATION_EXPIRED`.

### 6. Smaller choices

- **Leases.** `ReserveInventory` is refused (`INVALID_LEASE`) when its lease is not after
  database now, or lies more than `dcp.inventory.max-lease` (1 h) ahead (§6.7 rule 1).
- **Failed reservations.** Failed reserves (insufficient stock, unknown SKU, invalid lines or
  lease) all insert a `FAILED` reservation, with the attempted lines and per-line reasons. The
  outcome is then fixed for the order (one reservation per `orderId`).
- **Tombstones.** A tombstone is a `RELEASED` reservation without lines. A later
  `ReserveInventory` for that order fails with `ORDER_RELEASED`.
- **Adjustments.** The idempotency key is claimed, the stock changed and the response stored in
  one transaction. A concurrent duplicate blocks on the key's unique index and then replays the
  stored response, so it never adjusts twice. A request that fails releases its key.
- **No JPA.** Inventory uses plain JDBC with explicit SQL. Every statement's locking is visible in
  code review, and there is no persistence context whose flush order could change the lock order.

## Alternatives rejected

- **Serializable isolation instead of explicit row locks:** it adds retry loops on serialization
  failures, and an R1 run under contention would fail and retry instead of queueing.
- **One reply per type with a `refused` flag:** this would need a new routing key in the broker
  matrix, and `PROJECT_SPEC.md` §6.3 defines the reply set.
- **The sweeper emitting commit failures:** a commit may never come. The informational
  `InventoryReservationExpired` plus a deterministic commit answer is what §6.5 specifies.
