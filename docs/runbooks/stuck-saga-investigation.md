# Runbook: investigating a stuck saga

**Signals:** an order is in a non-final state longer than expected (customer report), the saga
funnel on Grafana's *Order saga funnel & reconciliation* dashboard shows orders piling up in one
state, or `saga_step_reissues_total` climbs for one step.
**Spec:** PROJECT_SPEC.md §6.6 (failure matrix), §6.7 (timeouts and leases), R4.

By design, no order stays silently non-final past its deadline (R4). A saga completes, hands off
to cancellation, or opens an alerted reconciliation case. "Stuck" therefore means one of:
waiting within its deadline, suspended with an open case, or a scheduler or consumer that is not
running.

## 1. Where is it?

```sql
-- order_db
SELECT o.id, o.status, o.saga_generation, s.id AS saga, s.saga_type, s.status AS saga_status,
       s.current_step, s.window_deadline_at, s.lease_expires_at, now() AS db_now
FROM orders o JOIN saga_instance s ON s.order_id = o.id
WHERE o.id = '<orderId>' ORDER BY s.saga_generation;

SELECT step, status, attempts, max_attempts, step_deadline_at, next_attempt_at, outcome
FROM saga_step WHERE saga_id = '<sagaId>' ORDER BY step_deadline_at NULLS LAST;

SELECT id, reason, status, auto_attempts, next_attempt_at FROM reconciliation_case
WHERE order_id = '<orderId>' AND status <> 'RESOLVED';
```

Deadlines are in **database time** (`db_now`), never compare them with your workstation clock.

## 2. Decide

| Observation | Meaning | Action |
|---|---|---|
| Step `IN_FLIGHT`, `step_deadline_at` in the future | Waiting for a reply within its timeout | Wait |
| Step `IN_FLIGHT`, deadline passed, `attempts` not increasing | The saga scheduler is not running | Check order-service is up and `dcp.order.scheduler.enabled` (true by default); restarting resumes from `saga_instance`/`saga_step` (F19) |
| `attempts` = `max_attempts` before commit | Re-issue budget exhausted: handoff to cancellation is due | It happens on the next scheduler tick; if not, as above |
| Command sent, no reply, participant healthy | Command or reply parked in a DLQ, or stuck in the sender's outbox | [DLQ runbook](dlq-replay.md), [outbox runbook](outbox-backlog.md) |
| Saga `SUSPENDED` with an open case | Waiting for reconciliation or an operator | [Reconciliation runbook](reconciliation-and-operator-actions.md) |
| Fence steps not `SUCCEEDED` | A successor is waiting for acknowledgements | [Generation-fence runbook](generation-fence-recovery.md) |

## 3. Follow the trace

Each order has one trace from the gateway's `POST /api/v1/orders` through every saga step
(ADR-0010). In Jaeger, open the trace of the order's request (search `api-gateway`, operation
`http post`, then the order's correlation id, which the gateway returned as `X-Correlation-Id`).
The last `publish <routing key>` without a matching `receive <routing key>` shows where the flow
stopped. A `receive` span with `messaging.outcome=retry` or `reject` shows a failing consumer, and
the span's exception event shows why.

Logs: every line carries `traceId`, `correlationId` and, while handling a message, `messageId`.
Filter by the order's correlation id across all services.

## 4. Never

- Never update `orders.status`, `saga_instance` or `saga_step` by hand. The intent columns are
  immutable by trigger, and a manual change can break I1–I9.
- Never publish a saga reply by hand. Use status queries through reconciliation (`RETRY`).

Automated coverage: `PlacementSagaIT` (lost replies recovered by re-issuing the same command),
`CancellationSagaIT` (deadlines, handoff, and F19: after a restart with overdue deadlines, fences are
re-issued before any handoff), and the E2E kill-and-restart scenarios (R4). See
[failure-coverage.md](../failure-coverage.md).
