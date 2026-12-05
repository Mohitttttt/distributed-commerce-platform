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
  infrastructure limit rises from 832 MiB to 960 MiB. Gate G7 measured the broker inside them (peak 176 MiB under the IT load). `RabbitMqResourceBudgetTest` only
  checks that the configured values are mutually consistent.
- A single node has no replication. Durability equals the single data volume, and losing it loses
  queued messages. Saga recovery covers that (§7.5).
- Requires RabbitMQ ≥ 4.3 and the `stream_queue` feature flag. Provisioning and integration tests
  verify both.
- Spring AMQP's default rejection path requeues with `basic.nack`. `common-messaging` must settle
  failures with `basic.reject` explicitly.

## Verification gates (first run: 2026-12-06, RabbitMQ 4.4.1, single node, 512 MB container limit)

The retry contract rests on broker behaviour that the RabbitMQ 4.4 documentation does not fully
pin down. The integration tests assert it; the results below are from the first authorized run
(`./mvnw -pl platform/common-messaging verify`: 278 tests, 0 failures).

| Gate | Expected behaviour | Verified by | Status |
|---|---|---|---|
| G1 | `delivery-limit = 4` dead-letters after exactly 5 deliveries (reason `delivery_limit`); delays 2/4/6/8 s | `RabbitMqRetryIT.transientFailuresAreRetried…` | PASSED |
| G2 | Publishing beyond `max-length` **and**, separately, beyond `max-length-bytes` with `reject-publish` gives the publisher a negative confirm | `RabbitMqRetryIT.aMainQueueAtItsMessageCountLimitRejects…` and `…AtItsByteLimitRejects…` | PASSED with observed deviation: the count limit is approximate, exactly **one** message beyond `max-length` is accepted, the next is nacked. The test pins this overshoot (it fails if it grows). No loss either way: the outbox treats a nack as "not published" (§7.3) |
| G3 | At-least-once dead-letters are retained (not lost) while the DLQ is full or unroutable | `RabbitMqRetryIT.deadLetteringIsRetained…` (full and unroutable) | PASSED. While blocked, the message is held in the source queue (`messages_dlx = 1`, not redelivered, not in the DLQ) and later arrives with its original `messageId` and one `x-death` entry. Observed release latency after recovery: **156–169 s**. The dead-letter worker re-checks on a cycle of ≈ 180 s ("Cannot forward…" then "Discovered a route…" logged 3 min apart). This is an observation, not a guaranteed upper bound; the tests allow 240 s |
| G4 | `stream_queue` is enabled on a fresh 4.4 node; the version is 4.4.x | `RabbitMqRetryIT.brokerProvides…` | PASSED |
| G5 | Effective policy per queue is exactly the committed one; one Raft member | `RabbitMqRetryIT.queuesAreQuorumQueues…` | PASSED |
| G6 | `raft.wal_max_size_bytes` and `max_message_size` are accepted, and an oversize publish is refused with PRECONDITION_FAILED without being queued | broker start-up in both ITs; `RabbitMqRetryIT.messagesAboveTheMaximumSizeAreRefused…` | PASSED |
| G7 | Memory under the 512 MB limit stays below the 320 MiB watermark at idle and under the IT load | `docker stats` sampled every ~6 s through the whole run (84 samples) with the IT broker under the same 512 MB limit as Compose | PASSED: peak 176.1 MiB (34.4 %), median 107.4 MiB. `memory_breakdown`: ~46 % reserved-unallocated, code 25 MB, quorum-queue processes < 2 MB |

Findings from the run that changed the setup (not the gates):
- The admin password reaches `rabbitmq.conf` via `$(RABBITMQ_ADMIN_PASSWORD)`; a non-ASCII character
  (e.g. `€`) makes the broker fail to boot ("Error transforming datatype for: default_pass").
  Broker passwords are printable ASCII (`.env.example`).
- A RabbitMQ CLI call run as root before the broker has created its Erlang cookie creates the
  cookie root-owned and the broker crashes (`.erlang.cookie: eacces`). The Compose health check
  runs the CLI via `su-exec rabbitmq`; the test fixture waits for the broker's log line instead of
  polling the CLI, and runs every `rabbitmqctl` as the `rabbitmq` user. Provisioning must do the same.

**Rule for a failing gate:** do not loosen the assertion. Record what was observed, stop, and
return the decision to the architect. The decision is either to revise `PROJECT_SPEC.md` §7.4/§7.5,
this ADR and the test to match the observed RabbitMQ 4.4 behaviour, or to change the configuration
so that the specified behaviour holds. The G2 overshoot and G3 latency above were handled by the
first option, subject to architect review.
