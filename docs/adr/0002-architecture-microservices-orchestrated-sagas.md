# ADR-0002: Microservices with orchestrated sagas, transactional outbox and database per service

- **Status:** Accepted (Phase 0, 2026-12-06)
- **Context source:** `PROJECT_SPEC.md` §1, §3, §6, §7

## Context

The platform must place, cancel and refund orders across inventory and payment without ever
overselling stock, confirming an order after cancellation has taken ownership, or leaving captured
funds on a cancelled order (`PROJECT_SPEC.md` §1.1 G1–G3). It must run on one 8 GB laptop
(Docker capped at 4 GB, §13) and stay free of paid services (§1.3).

## Decision

1. **Seven Spring Boot services** behind an API gateway: identity, catalog, inventory, order,
   payment and notification (§4). Each owns its data and its API.
2. **Database per service, one local instance.** Six PostgreSQL databases in one instance, each
   owned by a login role that cannot connect to the others (`infra/docker/postgres/init`). This
   keeps ownership boundaries at a fraction of the memory of six instances; Kubernetes deployments
   may split them.
3. **Orchestrated sagas, not choreography.** The order service is the single orchestrator for
   placement, cancellation and refund (§6). Every saga command carries a monotonic per-order
   `sagaGeneration`, and participants fence stale generations, so ownership transfer between sagas
   is explicit and testable. Choreography was rejected: with three saga types competing for one
   order, implicit event chains make the "who owns this order now" question unanswerable.
4. **No distributed transactions.** Cross-service consistency is eventual, via the saga.
5. **Transactional outbox + idempotent consumers.** State changes and outgoing messages commit in
   one local transaction; a relay publishes with publisher confirms; consumers deduplicate
   (§7.3, §8.2). Outbox polling was chosen over CDC (Debezium) because CDC adds a Kafka Connect
   runtime that does not fit the memory budget.
6. **RabbitMQ for commands, replies and events**, with quorum queues, broker-managed retry and
   at-least-once dead-lettering (ADR-0003). **Synchronous REST** only for reads where the caller
   needs an immediate answer, always with a service token, timeout and circuit breaker (§3.1).

## Consequences

- Every participant handler must be idempotent and generation-fenced; this is tested per phase
  (R- and F-series tests in §12 and §6.6).
- Recovery from lost or stuck messages is a saga concern (timeouts, status queries,
  reconciliation, §6.6–§6.8), not a broker concern.
- One PostgreSQL instance is a shared failure domain locally; that is accepted for development.
