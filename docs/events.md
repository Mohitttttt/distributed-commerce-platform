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

## Payment commands and replies (Phase 5)

Defined in `com.dcp.events.payment` (`PaymentContracts`, `PaymentMessages`), schema version 1. Order
has published these since Phase 4. Since Phase 5, payment-service consumes them from
`payment.commands.q`. The identity fields match Inventory's: `orderId`, `sagaId`, `step`, `sagaGeneration`,
`operationKey`. Replies use aggregate `PaymentOrder` / `orderId`.

| Message | Exchange / routing key | Payload / notes |
|---|---|---|
| `FenceOrder` | `commerce.commands` / `payment.fence` | Same shape as Inventory's fence |
| `AuthorizePayment` | `commerce.commands` / `payment.authorize` | `customerId`, `amount`, `currency` |
| `CapturePayment` | `commerce.commands` / `payment.capture` | |
| `VoidPayment` | `commerce.commands` / `payment.void` | |
| `RefundPayment` | `commerce.commands` / `payment.refund` | `amount`, `currency`, `refundAttemptId` (= the operation key) |
| `OrderFenced` | `commerce.replies` / `order.payment-fenced` | `acceptedGeneration` plus a snapshot: payment (`status`, `version`, accepted generation, amount, currency, authorization expiry) and recent receipts |
| `OrderFenceRejected` | `commerce.replies` / `order.payment-fence-rejected` | `reason`, `acceptedGeneration` |
| `PaymentAuthorized` | `commerce.replies` / `order.payment-authorized` | `paymentId`, `authorizationExpiresAt` |
| `PaymentDeclined` | `commerce.replies` / `order.payment-declined` | `reason` |
| `PaymentCaptured` | `commerce.replies` / `order.payment-captured` | `paymentId` |
| `PaymentCaptureFailed` | `commerce.replies` / `order.payment-capture-failed` | `reason` |
| `PaymentVoided` | `commerce.replies` / `order.payment-voided` | `resultingStatus` |
| `PaymentVoidRejected` | `commerce.replies` / `order.payment-void-rejected` | `reason` (`ALREADY_CAPTURED` turns the void into a refund) |
| `PaymentRefunded` | `commerce.replies` / `order.payment-refunded` | `refundAttemptId` |
| `PaymentRefundFailed` | `commerce.replies` / `order.payment-refund-failed` | `refundAttemptId`, `reason` |
| `StaleSagaCommandRejected` | `commerce.replies` / `order.payment-stale-command-rejected` | `commandType`, `acceptedGeneration` |

`OrderFenced`, `OrderFenceRejected` and `StaleSagaCommandRejected` share their type name with
Inventory's. Order's consumer selects the handler by the delivery's routing key (ADR-0007 §5).

**A pending refund across a fence (Phase 5, ADR-0008 §1).** A refund is asynchronous:
`RefundPayment` starts one durable attempt and is answered when that attempt settles. If a successor
fences the order while the attempt is pending, the attempt is held and does not change the payment.
The successor's fence snapshot shows `REFUND_PENDING`, so it sends `RefundPayment` itself. That
command adopts the same attempt (never a second refund), and `PaymentRefunded` or
`PaymentRefundFailed` answers the successor's saga and generation. A re-issue from the superseded
saga gets `StaleSagaCommandRejected`.

**Fence-only `CLOSE` (Phase 5, ADR-0008 §4).** A reconciliation case closed by an operator sends
`FenceOrder` to both participants with `sagaId = null`, `caseId` set and `controlOperationId = caseId`.
The `OrderFenced` and `OrderFenceRejected` replies echo `caseId`, and order-service routes them to the
case rather than to a saga.

**Status queries (not messages).** Reconciliation reads `GET /internal/v1/reservations?orderId=` and
`GET /internal/v1/payments?orderId=`. These need service tokens (`inventory.reservations.read`,
`payment.payments.read`) and are never routed by the gateway. Each response has the same snapshot
shape as `OrderFenced`: the accepted generation, the last control operation, the aggregate and its
recent operation receipts.

## Order events (Phase 4)

Defined in `com.dcp.events.order.OrderEvents`, schema version 1, published by order-service on
`commerce.events` with aggregate `Order` / `orderId`. Notification consumes them from Phase 6
(`notification.events.q`).

| Message | Routing key | Payload |
|---|---|---|
| `OrderConfirmed` | `order.confirmed` | `orderId, customerId, status, totalAmount, currency, reason, sagaGeneration` |
| `OrderRejected` | `order.rejected` | Same; `reason` is the reservation failure |
| `OrderCancelled` | `order.cancelled` | Same; `reason` is the cancellation trigger |
| `OrderRefunded` | `order.refunded` | Same (emitted by the refund saga, Phase 5) |
| `OrderReconciliationRequired` | `order.reconciliation-required` | `orderId, caseId, sagaId, reason, caseStatus, orderStatus` |

## Identity events (Phase 6)

Defined in `com.dcp.events.identity.IdentityEvents`, schema version 1, published by
identity-service through its outbox on `commerce.events` with aggregate `User` / `userId`. The
event is written in the registration transaction; a repeated registration of an existing email
emits nothing.

| Message | Routing key | Payload |
|---|---|---|
| `UserRegistered` | `identity.user-registered` | `userId, email` (normalised), `registeredAt` |

## Notification consumption (Phase 6, ADR-0009)

notification-service consumes `notification.events.q`, which is bound to the five order events
above and to `identity.user-registered`. Notification publishes nothing; the broker grants it
no write permission.

- **One notification per event.** A redelivered message is skipped by the inbox, and
  `source_event_id` (the event's `messageId`) is unique.
- **Transient delivery failures** (SMTP 4xx, connection errors) are retried by the broker: delays
  of 2, 4, 6 and 8 s, five deliveries in all. On the fifth failure the notification is marked
  `FAILED`, and the event is parked in `notification.events.q.dlq`.
- **Permanent failures** (SMTP 5xx, an undeliverable address) are parked at once.
- **Addresses.** `UserRegistered` supplies the customer's address.
  `OrderReconciliationRequired` goes to the operator address.
