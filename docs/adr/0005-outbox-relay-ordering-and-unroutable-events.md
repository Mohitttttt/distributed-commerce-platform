# ADR-0005: Outbox relay: ordering, publish outcomes and events without subscribers

- **Status:** Accepted (Phase 2, 2026-12-06; implements `PROJECT_SPEC.md` §7.3 in `common-messaging`)
- **Scope:** every publishing service (`catalog-service` first)

## Context

§7.3 fixes the outbox protocol: claim with a database-time lease, publish with confirms and the
mandatory flag outside any transaction, then complete conditionally on the claim token. It leaves
four implementation choices open:

1. how per-aggregate ordering is enforced across several relay instances;
2. how each broker outcome maps to the completion transaction;
3. what happens to an event that no queue is bound to. In the committed topology only
   `catalog.product-created` has a subscriber (Inventory); `catalog.product-updated` and
   `catalog.product-archived` have none. The mandatory flag returns these events;
4. how each service gets the table.

## Decision

### 1. Ordering: `seq` plus a head-of-aggregate claim

- `outbox_message.seq` (`bigint GENERATED ALWAYS AS IDENTITY`) records insertion order. This is a
  column beyond the list in §7.3.
- A row is claimable only if no earlier row of the same aggregate is still unpublished:
  `NOT EXISTS (... e.seq < o.seq AND e.published_at IS NULL)`, with `FOR UPDATE SKIP LOCKED`.
- A row that another relay is claiming or holding stays unpublished, so its successors stay
  ineligible. Concurrent relays therefore never publish two rows of one aggregate at the same time
  or out of order.
- A head row that is backing off also holds back its successors. This is the price of ordering;
  the `outbox_publish_failures` counter makes it visible.
- **Writer contract:** a business transaction takes the aggregate's row lock before it appends.
  Catalog does this with `saveAndFlush`, which also performs the `@Version` check. Concurrent
  writers of one aggregate therefore append in commit order: `seq` never orders an uncommitted
  row before a committed later one.

### 2. Publish outcomes

| Broker outcome | Completion |
|---|---|
| Positive confirm, routed | `published_at = now()`, claim cleared |
| Positive confirm, returned (unroutable) | See §3 |
| Negative confirm, or refused before sending (connect or authentication failure) | `attempts + 1`, `last_error`, `next_attempt_at = now() + min(base·2^attempts, max)`, claim cleared |
| No confirm within `confirm-timeout`, or channel closed with confirms pending (for example, an ACL refusal) | Nothing is written. The claim expires after `claim-ttl` and the row is republished. Consumers deduplicate on `messageId` |

- Confirms of one batch are awaited against a single deadline. `confirm-timeout` must be shorter
  than `claim-ttl`.
- A broker authorization failure is not counted as a business retry. It appears as an ambiguous
  outcome in the log and in `outbox_publish_failures{kind="ambiguous"}`.

### 3. Events without subscribers: `subscriber-optional-routes`

- Optionality is declared per route (`exchange/routing-key`) in
  `dcp.outbox.subscriber-optional-routes`. On such a route an unroutable message is recorded as
  published with `last_error = 'unroutable: no subscriber bound'` and counted in
  `outbox_published{outcome="no-subscriber"}`.
- Catalog lists only `commerce.events/catalog.product-updated` and
  `commerce.events/catalog.product-archived`, the routes with no binding in the committed
  topology.
- Every other unroutable message is a definite failure, retried with backoff. This includes
  `ProductCreated`, whose subscriber is Inventory, and all commands and replies. A lost binding
  therefore delays delivery but never drops an event a consumer depends on (`OutboxRelayIT`
  unbinds Inventory's queue to prove it).
- When a consumer is bound to an optional route, the route is removed from the list in the same
  change.
- **Why:** events on `commerce.events` are publish/subscribe. "Nobody subscribes yet" is a valid
  state for a route, and retrying would block every later event of the aggregate (see §1). A
  setting for the whole exchange would also hide a missing binding of a route that has
  subscribers, so optionality is per route.
- The mandatory flag is kept: missing bindings stay visible in the metric and the row's note,
  instead of being dropped silently.

### 4. One reference DDL, copied per service

- `common-messaging/src/main/resources/db/outbox/outbox_message.sql` holds the reference DDL.
- Each publishing service copies it verbatim into its own Flyway migration. A unit test
  (`OutboxSchemaTest`) fails if a copy differs.
- Flyway versions stay per service, and no shared migration location is needed.

### Other details

- **Message size.** The writer refuses an envelope over 120 KiB before inserting anything, so
  the business transaction fails. This leaves headroom under the broker's 128 KiB
  `max_message_size` (§7.5).
- **Retention.** Published rows older than `retention` (7 days) are purged hourly, in chunks of
  1,000.
- **No topology declared.** Services set `spring.rabbitmq.dynamic=false` and declare nothing,
  as §7.5 requires.
- **Starter.** Spring Boot 4.2 renamed the AMQP 0-9-1 starter to `spring-boot-starter-rabbitmq`.
  `spring-boot-starter-amqp` is now the AMQP 1.0 client.

## Consequences

- At-least-once delivery, as §7.3 requires. Duplicates are possible after an ambiguous outcome
  or a crash between confirm and completion.
- Delivery is strictly ordered per aggregate and unordered across aggregates.
- A permanently failing head row stalls its own aggregate only. It is visible as a growing
  `attempts` value, in `last_error`, and in the failure counters.
- `OutboxRelayIT` (real PostgreSQL and RabbitMQ, published as `catalog-service`) covers:
  - confirms and message properties;
  - unroutable events on optional and on required routes, including a required route whose
    binding was removed;
  - ACL refusal;
  - head-of-aggregate ordering;
  - stale claim tokens;
  - four concurrent relays: every row published exactly once, per-aggregate order kept;
  - writer transaction and size checks;
  - retention.
