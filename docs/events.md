# Message catalogue

Every message travels in the envelope of `PROJECT_SPEC.md` §7.2 (`com.dcp.events.MessageEnvelope`):
`messageId` (UUIDv7, the consumers' deduplication key), `messageType`, `schemaVersion`, `occurredAt`,
`producer`, `correlationId`, `causationId`, `aggregateType`, `aggregateId`, `traceparent` and `payload`.

- **Publishing.** Messages are published only through the transactional outbox (ADR-0005), with
  publisher confirms and the mandatory flag.
- **AMQP properties.** `message_id` = `messageId`, `type` = `messageType`,
  `correlation_id` = `correlationId`, persistent delivery, `content_type` = `application/json`.
  The headers repeat `messageId`, `messageType`, `schemaVersion` and `correlationId`.
- **Versioning.** Contracts are versioned. Within a schema version, changes are additive only.

## Implemented

| Message | v | Producer | Exchange / routing key | Consumers (queue) | Status |
|---|---|---|---|---|---|
| `ProductCreated` | 1 | catalog-service | `commerce.events` / `catalog.product-created` | inventory-service (`inventory.events.q`) | Published since Phase 2; a missing binding means retry, never a drop. Consumed since Phase 3: creates a stock item with zero stock (idempotent) |
| `ProductUpdated` | 1 | catalog-service | `commerce.events` / `catalog.product-updated` | none bound yet | Published; recorded as "no subscriber" (ADR-0005) |
| `ProductArchived` | 1 | catalog-service | `commerce.events` / `catalog.product-archived` | none bound yet | Published; recorded as "no subscriber" (ADR-0005) |

### Product event payload (v1), shared by all three

| Field | Type | Notes |
|---|---|---|
| `productId` | UUID | Aggregate id (also `aggregateId`) |
| `sku` | string | Immutable |
| `name` | string | |
| `price` | decimal (2 places) | |
| `currency` | string | ISO 4217 |
| `status` | `DRAFT` \| `ACTIVE` \| `ARCHIVED` | |
| `categoryId` | UUID or null | |
| `version` | integer | Product version after the change. A consumer ignores a snapshot older than one it has already applied |
| `updatedAt` | timestamp (UTC) | |

`correlationId` is the product id, and `causationId` is null (the change comes from an API request).

## Inventory commands and replies (Phase 3)

Defined in `com.dcp.events.inventory` (`InventoryContracts`, `InventoryMessages`), schema
version 1.

**Commands.** Only order-service may publish these (broker topic permissions). They arrive on
`inventory.commands.q`, and Inventory dispatches a type only when it arrives under its own routing
key (ADR-0006).

**Fields.** Every business command carries `orderId`, `sagaId`, `step`, `sagaGeneration` and a
stable `operationKey`, and every reply echoes them.

**Envelope.** Replies are written to Inventory's outbox with aggregate `InventoryOrder` /
`orderId`, so all replies about one order are published in order. `correlationId` is the
command's; `causationId` is the command's `messageId`.

| Message | Exchange / routing key | Payload / notes |
|---|---|---|
| `FenceOrder` | `commerce.commands` / `inventory.fence` | `orderId, expectedPreviousGeneration, newGeneration, controlOperationId, sagaId \| caseId, step`. Accepted only when the accepted generation equals `expectedPreviousGeneration` and `newGeneration` is one higher; the same fence again is answered idempotently |
| `ReserveInventory` | `commerce.commands` / `inventory.reserve` | `lines[{sku, quantity}]` (1–100 distinct SKUs, quantity 1–10000), `leaseExpiresAt` (after Inventory's database now, at most `max-lease` ahead) |
| `CommitInventory` | `commerce.commands` / `inventory.commit` | |
| `ReleaseInventory` | `commerce.commands` / `inventory.release` | Unknown order → `RELEASED` tombstone |
| `RestockInventory` | `commerce.commands` / `inventory.restock` | |
| `OrderFenced` | `commerce.replies` / `order.inventory-fenced` | `acceptedGeneration` plus a snapshot: generation, last control operation, reservation (`status`, `version`, accepted generation, lease, lines), and the 50 most recent receipts |
| `OrderFenceRejected` | `commerce.replies` / `order.inventory-fence-rejected` | `reason`: `GENERATION_MISMATCH` \| `INVALID_GENERATION` \| `OPERATION_MISMATCH`; `acceptedGeneration` |
| `InventoryReserved` | `commerce.replies` / `order.inventory-reserved` | `reservationId`, `leaseExpiresAt`, lines sorted by SKU |
| `InventoryReservationFailed` | `commerce.replies` / `order.inventory-reservation-failed` | `reason`: `INSUFFICIENT_STOCK` \| `UNKNOWN_SKU` \| `ORDER_RELEASED` \| `RESERVATION_EXISTS` \| `INVALID_LEASE` \| `INVALID_LINES`; `lineFailures[{sku, requested, available, reason}]` |
| `InventoryCommitted` | `commerce.replies` / `order.inventory-committed` | `reservationId` |
| `InventoryCommitFailed` | `commerce.replies` / `order.inventory-commit-failed` | `reason`: `RESERVATION_EXPIRED` \| `RESERVATION_RELEASED` \| `RESERVATION_NOT_FOUND` |
| `InventoryReleased` | `commerce.replies` / `order.inventory-released` | `resultingStatus` (`RELEASED`, or the no-op state `EXPIRED`/`FAILED`/`RESTOCKED`) |
| `InventoryRestocked` | `commerce.replies` / `order.inventory-restocked` | `reservationId` |
| `StaleSagaCommandRejected` | `commerce.replies` / `order.inventory-stale-command-rejected` | `commandType`, `acceptedGeneration`; nothing was changed |
| `InventoryReservationExpired` | `commerce.replies` / `order.inventory-reservation-expired` | Informational (§6.5), from the lease sweeper: `reservationId`, `acceptedGeneration`, `leaseExpiresAt` |

**No reply.** A `ReleaseInventory` on committed stock, or a `RestockInventory` on a reservation
that was never committed, gets no reply. It is recorded as a `REFUSED` receipt and surfaces through
the status query (ADR-0006 §4).

**Status query.** `GET /internal/v1/reservations?orderId=` (scope `inventory.reservations.read`)
returns the same snapshot as `OrderFenced`.

## Planned

These messages are fixed by the topology in `infra/docker/rabbitmq/topology.json` and by
`PROJECT_SPEC.md` §6–§7. They are documented here in the phase that implements them:

- **Payment commands** (Phase 5): `payment.authorize`, `capture`, `void`, `refund`, `fence`.
- **Payment replies to Order:** `order.payment-*`.
- **Order events:** `order.confirmed`, `order.rejected`, `order.cancelled`, `order.refunded`,
  `order.reconciliation-required`.
- **Identity events:** `identity.user-registered`.
