# Runbook: dead-letter queue (DLQ) replay

**Alert:** `DeadLetterQueueNotEmpty` (warning, `dlq_messages > 0` for 1 minute).
**Dashboard:** Grafana → *Messaging health* (DLQ depth per queue, consumed messages by outcome).
**Spec:** PROJECT_SPEC.md §7.4 (broker-managed retry and dead-lettering), F8, F10, F22, R8.

## What a parked message means

Every main queue has a delivery limit of 4. A message is parked in `<queue>.dlq` when:

| `x-death` reason | Cause | Typical origin |
|---|---|---|
| `rejected` | The consumer classified the failure as **permanent**: malformed body, unknown type or version, type not allowed on that routing key, validation error | A producer bug or a contract mismatch (F22) |
| `delivery_limit` | Five deliveries failed **transiently**, about 20 s in total: database down, timeouts, lock conflicts | An outage longer than the retry budget (F8, F10) |

A parked message never leaves an order silently stuck. The saga's step deadlines re-issue or
query the command, and reconciliation opens a case if the outcome stays unknown (§6.6). Replay
speeds up recovery; correctness does not depend on it.

## 1. Inspect

```bash
# Depth of every DLQ (administrator credentials from infra/docker/.env)
docker compose -f infra/docker/docker-compose.yml exec -u rabbitmq rabbitmq \
  rabbitmqctl -p dcp list_queues name messages | grep '\.dlq'

# List the parked messages of one queue without moving them
infra/docker/rabbitmq/dlq-replay.sh inventory.commands.q --dry-run
```

The dry run prints one line per message: message id, type, original exchange and routing key,
`x-death` reason and count. Every message is left in the DLQ.

Find the failure in the consumer's logs by `messageId` (JSON logs, field `messageId`). Its trace
is in Jaeger: search the consuming service for `receive <routing key>` spans with
`messaging.outcome=reject`.

## 2. Fix the cause first

- **`rejected`:** replaying without a fix parks the message again at once. Deploy the corrected
  consumer or producer first. If the message itself is wrong (for example a producer bug wrote an
  invalid body), do **not** replay it: record it in the incident and purge it (step 4).
- **`delivery_limit`:** confirm that the dependency is healthy again: the service's readiness
  (`/actuator/health/readiness` covers the database and broker) and the `ServiceDown` alert.

## 3. Replay

```bash
infra/docker/rabbitmq/dlq-replay.sh inventory.commands.q           # the whole current backlog
infra/docker/rabbitmq/dlq-replay.sh inventory.commands.q --max 10  # at most 10 messages
```

How it works:
- The tool connects as the broker administrator. No application identity may read a DLQ or write
  to `commerce.dlx` (§7.1).
- It takes each message with manual acknowledgement. It reads the original exchange and routing
  key from the message's first `x-death` entry, and republishes the unchanged body and properties
  there with publisher confirms and the mandatory flag.
- It acknowledges the DLQ copy only after the broker has confirmed **and routed** the
  republished message.
- A message without a recoverable origin, or one the broker does not confirm, stays in the DLQ.
  The tool reports it and exits non-zero.

The guarantee is **at least once**, as for dead-lettering itself. A crash between confirm and
acknowledgement leaves a copy in both places, and the consumer's inbox deduplicates it by
`messageId` (§8.2). The tool processes at most the depth it saw at start, so a message that fails
again and is re-parked during the run is not replayed in a loop.

The original routing key matters. Consumers trust a message type only on its contract routing key
(`InboxDispatcher`), so replaying through the default exchange would just reject the message again.

## 4. Purge (only for messages that must never be processed)

```bash
docker compose -f infra/docker/docker-compose.yml exec -u rabbitmq rabbitmq \
  rabbitmqctl -p dcp purge_queue inventory.commands.q.dlq
```

Purging is irreversible. Before purging a saga command or reply, check that the order's saga has
moved on or that a reconciliation case covers it ([reconciliation runbook](reconciliation-and-operator-actions.md)).

## 5. Verify

- `dlq_messages{queue="<queue>.dlq"}` returns to 0, and the alert resolves after the next scrape.
- `messages_consumed_total{queue="<queue>",outcome="ack"}` increases by the number replayed.
- For saga traffic: the affected orders reach a final state, or their cases resolve
  (`reconciliation_cases_unresolved`).

Automated coverage: `DlqReplayIT` (a permanent failure is parked, then replayed to its original
routing key and consumed exactly once; a message without `x-death` stays parked; the dry run
moves nothing). `InboxConsumerIT` and `RabbitMqRetryIT` cover parking itself (R8).
