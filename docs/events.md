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
| `ProductCreated` | 1 | catalog-service | `commerce.events` / `catalog.product-created` | inventory-service (`inventory.events.q`) | Published since Phase 2; a missing binding means retry, never a drop. Inventory's consumer arrives in Phase 3 |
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

## Planned

These messages are fixed by the topology in `infra/docker/rabbitmq/topology.json` and by
`PROJECT_SPEC.md` §6–§7. They are documented here in the phase that implements them:

- **Inventory commands** (Phase 3–4): `inventory.reserve`, `commit`, `release`, `restock`, `fence`.
- **Payment commands** (Phase 5): `payment.authorize`, `capture`, `void`, `refund`, `fence`.
- **Replies to Order:** `order.*`.
- **Order events:** `order.confirmed`, `order.rejected`, `order.cancelled`, `order.refunded`,
  `order.reconciliation-required`.
- **Identity events:** `identity.user-registered`.
