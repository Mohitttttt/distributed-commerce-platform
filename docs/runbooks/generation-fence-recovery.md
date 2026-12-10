# Runbook: generation-fence recovery

**Alerts:** `SagaFenceDeadlinePassed` (a fence acknowledgement missed its deadline),
`StaleSagaCommandsRepeated` (more than 3 stale-command rejections in 10 minutes),
`ParticipantGenerationMismatch` (critical).
**Spec:** PROJECT_SPEC.md §6.2.5–§6.2.6 (fence protocol), F36–F39, R12; ADR-0006, ADR-0007.

## Background

Each order has a monotonic saga generation. Before a successor saga (cancellation, refund, repair,
operator-assigned) issues any business command, Order sends `FenceOrder(generation)` to Inventory
and Payment. Each participant locks its per-order fence row (`order_fence`, `payment_order_fence`),
raises `accepted_generation`, and replies `OrderFenced` with an authoritative snapshot. From then
on, commands of an older generation are rejected (`StaleSagaCommandRejected`). Compensation is
derived **only** from the two snapshots, and only after both are durable.

## Symptom → cause → action

### `SagaFenceDeadlinePassed`: an acknowledgement is late (F38)

- **Cause:** the participant is down or slow, or the fence command or its reply is parked in a DLQ.
- **Automatic:** Order re-issues the **same** `FenceOrder` (same generation and control operation)
  with backoff. The participant answers idempotently with its current snapshot. No compensation is
  issued until both acknowledgements are recorded. After the retry budget, a reconciliation case
  is opened.
- **Operator:** restore the participant, and replay the DLQ if it holds `FenceOrder` or
  `OrderFenced` ([DLQ runbook](dlq-replay.md)). Check progress:

  ```sql
  -- order_db
  SELECT s.id, s.saga_type, s.saga_generation, st.step, st.status, st.attempts, st.step_deadline_at
  FROM saga_instance s JOIN saga_step st ON st.saga_id = s.id
  WHERE s.order_id = '<orderId>' AND st.step IN ('FENCE_INVENTORY', 'FENCE_PAYMENT');
  ```

### `StaleSagaCommandsRepeated` (F36, F37)

Old-generation commands are arriving after a fence. Some are expected (redelivered commands of a
handed-off placement), and they are rejected without side effects. Repeated bursts mean a
producer is still emitting old-generation commands.
- Find the participant and command in `stale_saga_commands_rejected_total{participant,command}`
  and in the participant's logs (`StaleSagaCommandRejected`, with `orderId`).
- Check the order has exactly one active saga, the newest generation (index
  `saga_one_active_per_order`).
- A rejection is safe by design (R12). Escalate only if an old-generation saga keeps re-issuing,
  which would be a defect, not an operational issue.

### `ParticipantGenerationMismatch`: unexpected generation (F39)

A participant reported a generation other than the active saga's or its recorded predecessor's.
Order never guesses through this: it opens an `INTENT_CONFLICT` case (`AWAITING_OPERATOR`) and
issues no business command.

1. Compare the three generations:

   ```sql
   -- order_db
   SELECT saga_generation, saga_type, status FROM saga_instance WHERE order_id = '<orderId>' ORDER BY 1;
   -- inventory_db
   SELECT accepted_generation, fence_saga_id, fence_case_id, fence_step FROM order_fence WHERE order_id = '<orderId>';
   -- payment_db
   SELECT accepted_generation, fence_saga_id, fence_case_id, fence_step FROM payment_order_fence WHERE order_id = '<orderId>';
   ```

2. A participant **ahead** of Order usually means Order's database was restored to an older
   point, losing saga rows (see [database recovery](database-recovery.md)). A participant
   **behind** means a lost fence, so resolve the late acknowledgement first.
3. **Never lower a participant's generation, and never skip one by hand.** Recover through the
   case: `QUARANTINE_SAGA`, then `ASSIGN_INTENT` (the successor gets a new generation above every
   participant's) or a fence-only `CLOSE`
   ([reconciliation runbook](reconciliation-and-operator-actions.md)).

## Verify

- Both fence steps of the active saga are `SUCCEEDED`, and its compensation steps have been
  derived.
- `participant_generation_mismatches` returns to 0, and no new `deadline_passed` fence outcomes
  appear.

Automated coverage: `InventoryConcurrencyIT` and `PaymentCommandsIT` (F36 races, F37 stale
commands), `StaleCommandInterleavingIT` (randomized interleavings), `ReconciliationIT` (F38 lost
and duplicate acknowledgements, F39 mismatch), `CancellationSagaIT` (compensation from snapshots).
