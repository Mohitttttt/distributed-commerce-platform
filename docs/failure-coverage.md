# Failure-scenario and resilience coverage (Phase 8)

Where each failure scenario of PROJECT_SPEC.md §6.6 that Phase 8 closes, and each resilience
requirement of its exit criterion (R4, R6, R7, R8, R10, R12), is demonstrated by an automated
test. F1–F17 and F23–F35 were closed in Phases 3–6 (see the Javadoc of each `*IT`, which lists the
scenarios it covers). Runbooks: [docs/runbooks](runbooks/).

## Failure scenarios F18–F22 and F36–F39

| # | Scenario | Test | Module |
|---|---|---|---|
| F18 | Catalog unavailable during `POST /orders` | `OrderApiIT.aCatalogOutageCreatesNothingAndLeavesTheKeyRetryable`: `503` + `Retry-After`, no order, key retryable | order-service |
| F19 | Orchestrator crash mid-saga | `PlacementSagaIT.lostRepliesAreRecoveredByReissuingTheSameCommand`; `CancellationSagaIT.afterARestartWithFenceAndPreCommitDeadlinesOverdueTheFencesAreReissuedBeforeAnyHandoff` (state and deadlines are persisted; the scheduler's first pass after a restart is the recovery); E2E `ResilienceIT.r4TheOrchestratorKilledMidSagaResumesAfterRestartAndConfirms` kills Order with SIGKILL mid-saga | order-service, e2e-tests |
| F20 | Participant crash mid-processing | Rolled back: `InboxConsumerIT.aTransientFailureRollsBackAndIsRedeliveredByTheBroker`, `RabbitMqRetryIT.aConsumerThatDiesWithUnacknowledgedDeliveriesCountsAsAFailedDelivery`. Committed, ack lost: `InventoryMessagingIT.aSagaDrivesInventoryThroughTheBroker` (redelivery deduplicated, one stored reply), `InboxConsumerIT.aMessageDeliveredTwiceHasOneEffect` | common-messaging, inventory-service |
| F21 | RabbitMQ outage | `OutboxRelayIT.r6RowsWrittenWhileTheBrokerIsUnreachableStayPendingAndDrainOnceItReturns`; deadlines after recovery follow the uncertainty rule: `CancellationSagaIT` (re-issue or status query, never blind compensation after commit) | common-messaging, order-service |
| F22 | Poison message | `InboxConsumerIT.aPermanentFailureIsDeadLetteredWithoutEffect`, `.unknownTypesUnsupportedVersionsAndMalformedBodiesAreDeadLettered`; replay after the fix: `DlqReplayIT` | common-messaging |
| F36 | Old-generation command racing `FenceOrder` | `InventoryConcurrencyIT` (F36 / R12 race on real transactions); `PaymentCommandsIT`; `CancellationSagaIT.theFenceSnapshotDecidesCompensationForEffectsThePlacementNeverSaw` | inventory, payment, order |
| F37 | Stale command after the fence | `InventoryCommandsIT`, `PaymentCommandsIT` (rejected with `StaleSagaCommandRejected`, no side effect) | inventory, payment |
| F38 | Lost or duplicate fence acknowledgement | `ReconciliationIT` (overdue fence re-issued with the same generation; a duplicate acknowledgement changes nothing) | order-service |
| F39 | Participant generation mismatch | `ReconciliationIT.c0AParticipantAtAnotherGenerationIsAConflictAndNothingIsIssued`; `PlacementSagaIT.aFenceAcknowledgedAtTheWrongGenerationOpensAnIntentConflict` | order-service |

## Resilience requirements

| # | Requirement | Demonstrated by |
|---|---|---|
| R4 | Killing a service mid-saga never leaves a silent non-final order | E2E `ResilienceIT`: Order killed mid-saga and restarted → `CONFIRMED`; Payment down past the deadline → handoff, then `CANCELLED` with nothing held once it returns. Module level: F19 row above, `ReconciliationIT` (claim leases survive a crashed reconciliation run) |
| R6 | Broker unavailability loses no message | `OutboxRelayIT.r6RowsWrittenWhileTheBrokerIsUnreachableStayPendingAndDrainOnceItReturns` |
| R7 | Redis unavailability degrades gracefully | `CatalogRedisDownIT` (catalog served from PostgreSQL), `RedisDownLoginProtectionIT` (lockout in PostgreSQL, stricter local throttle), `GatewayRedisDownIT` (local rate limiter, never unlimited on auth routes) |
| R8 | Poison messages reach the DLQ after bounded retries and do not block the queue | `RabbitMqRetryIT` (delivery limit, delayed retry, at-least-once dead-lettering, a full or unroutable DLQ retains the message), `InboxConsumerIT`; replay: `DlqReplayIT` |
| R10 | Every F1–F39 has an automated recovery test | This table for F18–F22 and F36–F39; earlier phases for the rest |
| R12 | Stale-command safety for every tested interleaving | `StaleCommandInterleavingIT` (randomized interleavings, Payment), `InventoryConcurrencyIT`, `ReconciliationIT.r12CloseFencesBothParticipantsAndClosesOnlyOnceTheInvariantIsProven`, property tests in order-service |

## End-to-end suite (`e2e-tests`, `-Pe2e`)

Black-box, through the gateway only (PROJECT_SPEC.md §14):

| Suite | Scenarios |
|---|---|
| `OrderLifecycleIT` | confirmed, rejected (insufficient stock), payment declined, customer cancel, admin refund (and no second refund, F32), idempotent retry (R3) |
| `ResilienceIT` | timeout (Payment down past the pre-commit deadline), orchestrator kill and restart mid-saga (R4) |

Run it against the Compose `services` profile (CI's `e2e` job) or against host JVMs
(`e2e-tests/scripts/host-services.sh`); see README "End-to-end tests".
