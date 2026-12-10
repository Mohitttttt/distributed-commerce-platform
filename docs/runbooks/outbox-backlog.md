# Runbook: outbox backlog

**Alert:** `OutboxPublishLagHigh` (warning: `outbox_publish_lag_seconds > 60` for 2 minutes).
**Dashboard:** Grafana → *Messaging health* (`outbox_pending_messages`, `outbox_publish_lag_seconds`
per service).
**Spec:** PROJECT_SPEC.md §7.3 (transactional outbox), F21, R6; ADR-0005.

## Background

Every service writes its messages to `outbox_message` in the business transaction. A relay
thread claims pending rows with a lease, publishes them with publisher confirms and the mandatory
flag, and marks them published. Rows of one aggregate are published in order: a later row waits
until the earlier one is published. Nothing is lost while the broker is down. Rows accumulate and
drain on recovery (R6). The lag is the age of the oldest unpublished row.

## 1. Diagnose

Connect to the affected service's database (for example `order_db` as its owner role):

```sql
-- Size and age of the backlog
SELECT count(*), min(created_at), max(attempts) FROM outbox_message WHERE published_at IS NULL;

-- Why the oldest rows are stuck
SELECT id, aggregate_type, aggregate_id, message_type, routing_key, attempts, last_error,
       next_attempt_at, claimed_by, claim_expires_at
FROM outbox_message WHERE published_at IS NULL ORDER BY seq LIMIT 20;
```

| `last_error` / symptom | Cause | Action |
|---|---|---|
| `not sent: ...ConnectException` / `AmqpConnectException` | Broker unreachable | Restore RabbitMQ (`docker compose ... ps rabbitmq`, its health check). Rows drain on their own |
| `nack: ...` or `reject-publish` overflow | Target queue full (`max-length` 20 000 / 32 MiB) | Find the slow or down consumer of that queue and fix it; the relay retries with backoff |
| `unroutable: 312 NO_ROUTE` | A required binding is missing | Re-run `infra/docker/rabbitmq/provision.sh` (topology is idempotent) |
| `ACCESS_REFUSED` / channel closed | The service's broker user lacks write permission on that exchange/key | A code or ACL bug: compare `access-control.json`; never widen permissions ad hoc |
| `no confirm within the timeout` | Broker overloaded or paused | Check broker memory (watermark 320 MiB) and disk alarms |
| Rows claimed but never completed, `claim_expires_at` in the past | The relay crashed mid-batch | Nothing to do: expired claims are reclaimed automatically |
| Lag grows but `attempts` stays 0 | The relay is not running | Check the service is up and `dcp.outbox.relay-enabled` is not `false` |

One stuck row blocks only later rows **of the same aggregate**. Other aggregates continue.

## 2. Recover

- Fix the cause from the table. **Do not** edit `published_at`, delete pending rows, or republish
  by hand. The relay's ordering and idempotency depend on them.
- To retry at once after a fix instead of waiting for backoff:

  ```sql
  UPDATE outbox_message SET next_attempt_at = now() WHERE published_at IS NULL;
  ```

- If a row can never be published (a message refused permanently because of a code bug), deploy
  the fix first. A row deleted by hand loses the message, and only reconciliation would notice the
  missing saga step.

## 3. Verify

- `outbox_pending_messages` falls to its normal level (usually 0), and `outbox_publish_lag_seconds`
  falls below 60 s, which resolves the alert.
- Downstream: `messages_consumed_total` increases on the consuming services. Saga deadlines
  evaluated during the outage follow the uncertainty rule (F21): re-issue or status query, never
  blind compensation after commit.

Automated coverage: `OutboxRelayIT` (confirms, unroutable and refused publishes, ordering, claim
expiry, concurrent relays, and R6: rows written while the broker is unreachable stay pending and
drain, each published once, once it is back), `OutboxGaugesIT`.
