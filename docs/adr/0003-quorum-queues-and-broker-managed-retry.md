# ADR-0003: Quorum queues with broker-managed retry and at-least-once dead-lettering

- **Status:** Accepted (human approval, Phase 0.3, 2026-12-06: "Option B is approved")
- **Supersedes:** the classic-queue default and TTL retry-queue design in earlier `PROJECT_SPEC.md` §7.4/§7.5

## Context

The broker security design (`PROJECT_SPEC.md` §7.1) gives no application identity write access to
`commerce.dlx` or to any queue. Retries and parking must therefore work without an application
republishing a message. Two options were compared:

- **A: classic durable queues + TTL retry queues.** Dead-lettering is at-most-once: a message can
  be lost if dead-lettering fails. There is no broker delivery limit, so a poison message can loop
  forever. A queue has one dead-letter target, so retry and parking cannot both be broker-only.
- **B: quorum queues** with broker-native delayed retry (RabbitMQ ≥ 4.3), a bounded
  `delivery-limit`, and the `at-least-once` dead-letter strategy.

## Decision

Option B. All queues are durable quorum queues, declared centrally from
`infra/docker/rabbitmq/topology.json` and configured by administrator-only policies. The policy
values are in `PROJECT_SPEC.md` §7.5. Consumers settle with `basic.ack`, with `basic.reject`
(`requeue=true` for transient failures), or with `basic.reject` (`requeue=false` for permanent
failures). Requeueing failures with `basic.nack` is prohibited.

Settings are policies, not queue arguments, because:
- RabbitMQ documents `dead-letter-strategy` only as a policy key;
- for quorum queues the policy value of `overflow` beats a queue argument;
- policies can be corrected without recreating queues.

## Consequences

- No broker-side loss path during retry or parking. A full or unroutable DLQ applies back-pressure
  instead of losing messages. The cost is possible duplicates in DLQs, which consumer idempotency
  (§8.2) already handles.
- Backoff is linear and capped (2 s, 4 s, 6 s, 8 s), with no jitter. This deviates from
  "exponential + jitter" and is accepted.
- Memory: the Raft WAL is capped at 32 MB (`raft.wal_max_size_bytes`). The RabbitMQ container
  limit rises from 384 MB to 512 MB, and the watermark from 200 MiB to 320 MiB. The total
  infrastructure limit rises from 832 MiB to 960 MiB.
- A single node has no replication. Durability equals the single data volume, and losing it loses
  queued messages. Saga recovery covers that (§7.5).
- Requires RabbitMQ ≥ 4.3 and the `stream_queue` feature flag. Provisioning and integration tests
  verify both.
- Spring AMQP's default rejection path requeues with `basic.nack`. `common-messaging` must settle
  failures with `basic.reject` explicitly.

## Open verification items (first run of `RabbitMqAuthorizationIT` / `RabbitMqRetryIT`)

- The exact `delivery-limit` boundary. Expected: 5 deliveries for a limit of 4.
- How effective policies are reported.
- That the `stream_queue` flag is enabled on a fresh node.
- That the `raft.wal_max_size_bytes` key is accepted (an unknown key prevents broker start).
- The memory actually used under the 512 MB limit.
- Publisher nack on `reject-publish` overflow. This is not documented. Until it is verified, the
  outbox treats any nack, return or timeout as "not published" (§7.3).
