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
  infrastructure limit rises from 832 MiB to 960 MiB. These are configured bounds; that the broker
  actually fits them is **unverified** until gate G7 is measured. `RabbitMqResourceBudgetTest` only
  checks that the configured values are mutually consistent.
- A single node has no replication. Durability equals the single data volume, and losing it loses
  queued messages. Saga recovery covers that (§7.5).
- Requires RabbitMQ ≥ 4.3 and the `stream_queue` feature flag. Provisioning and integration tests
  verify both.
- Spring AMQP's default rejection path requeues with `basic.nack`. `common-messaging` must settle
  failures with `basic.reject` explicitly.

## Verification gates (status: PENDING until the first authorized integration-test run)

The retry contract rests on broker behaviour that the RabbitMQ 4.4 documentation does not fully
pin down. Each gate below is **pending**, not established. The integration tests assert the
expected behaviour; they are the gate, not proof that it already holds.

| Gate | Expected behaviour | Verified by | Status |
|---|---|---|---|
| G1 | `delivery-limit = 4` dead-letters after exactly 5 deliveries (reason `delivery_limit`) | `RabbitMqRetryIT.transientFailuresAreRetried…` | PENDING |
| G2 | Publishing beyond `max-length` **and**, separately, beyond `max-length-bytes` with `reject-publish` gives the publisher a negative confirm | `RabbitMqRetryIT.aMainQueueAtItsMessageCountLimitRejects…` and `…AtItsByteLimitRejects…` (byte limit reached long before the count limit) | PENDING |
| G3 | At-least-once dead-letters are retained (not lost) while the DLQ is full or unroutable | `RabbitMqRetryIT.deadLetteringIsRetained…` (full and unroutable). RabbitMQ documents no metric for dead letters pending in the source queue, so retention is proven by identity: the uniquely identified message, rejected once and not redelivered, reaches no DLQ during the outage, and then arrives with a single `x-death` entry | PENDING |
| G4 | `stream_queue` is enabled on a fresh 4.4 node; the version is 4.4.x | `RabbitMqRetryIT.brokerProvides…` | PENDING |
| G5 | Effective policy per queue is exactly the committed one; one Raft member | `RabbitMqRetryIT.queuesAreQuorumQueues…` | PENDING |
| G6 | `raft.wal_max_size_bytes` and `max_message_size` are accepted (an unknown key prevents broker start), and an oversize publish is refused with PRECONDITION_FAILED without being queued | broker start-up in both ITs; `RabbitMqRetryIT.messagesAboveTheMaximumSizeAreRefused…` | PENDING |
| G7 | Memory under the 512 MB limit stays below the 320 MiB watermark at idle and under the IT load (including the 32 MiB byte-limit test) | manual `docker stats` reading during the first run; until then the memory budget is a configured bound, not a verified fit | PENDING |

**Rule for a failing gate:** do not loosen the assertion. Record what was observed, stop, and
return the decision to the architect. The decision is either to revise `PROJECT_SPEC.md` §7.4/§7.5,
this ADR and the test to match the observed RabbitMQ 4.4 behaviour, or to change the configuration
so that the specified behaviour holds. Until G2 is verified, the outbox already treats any nack,
return or confirm timeout as "not published" (§7.3), so G2 cannot cause message loss either way.
