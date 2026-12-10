# Runbook: database recovery (point-in-time restore)

**Spec:** PROJECT_SPEC.md §6.8.8 (unreadable saga rows freeze the order), F34; AGENTS.md rule 6.

Each service owns one PostgreSQL database (`identity_db`, `catalog_db`, `inventory_db`,
`order_db`, `payment_db`, `notification_db`). In the local stack they share one PostgreSQL
instance with a single data volume (`pg-data`), no WAL archiving, and no replica. Locally a lost
volume is lost data. A production deployment must provide what is described here.

## Production prerequisites

- Continuous WAL archiving and base backups per database cluster (for example pgBackRest or a
  managed PostgreSQL's point-in-time recovery), with tested restores.
- Restores are done **per service database**. Never restore one database to cover a problem in
  another.

## When to restore

- Storage-level corruption or an unreadable saga row (F34). The order is frozen (`INTENT_UNAVAILABLE`
  case) and nothing automatic runs for it.
- Accidental destructive changes.

## Procedure

1. **Stop the affected service** (and only it). Its peers keep running; messages to it wait in
   their outboxes and in its queues (R6).
2. **Restore** its database to the latest consistent point before the incident (PITR target time
   or LSN). Keep the damaged copy for analysis.
3. **Understand what moved backwards.** A restore loses that database's most recent writes:
   - **Order restored:** participants may have accepted a **higher generation** than Order now
     knows. Order must never re-use a generation. Before restarting, compare generations per
     order ([generation-fence runbook](generation-fence-recovery.md)). Mismatches surface as
     `INTENT_CONFLICT` cases (F39) and need an operator.
   - **Inventory or Payment restored:** operations acknowledged after the restore point are gone
     from the participant, but Order recorded their replies. Reconciliation's status queries and
     the invariant sweep detect the difference (`OUTCOME_UNRESOLVED`, `INVARIANT_VIOLATION` cases).
     Idempotent re-issue recreates lost effects where the saga is still running.
   - **Outbox rows** written after the restore point are lost with the database. Consumers
     deduplicate re-sent messages by `messageId`, and missing ones are recovered by saga deadlines
     and reconciliation.
4. **Restart the service.** Flyway validates the schema (`ddl-auto=validate`); never edit a
   migration.
5. **Run the invariant sweep early** if Order or a participant was restored. It runs every minute
   and rechecks orders not checked within `recheck-after` (1 h). Lowering `recheck-after`
   temporarily re-checks every final order sooner.
6. **Work the cases** that appear ([reconciliation runbook](reconciliation-and-operator-actions.md)).
   Quarantine frozen sagas, then `ASSIGN_INTENT` or `CLOSE`.

## Local stack: reset instead of restore

```bash
docker compose -f infra/docker/docker-compose.yml down -v   # deletes pg-data and rabbitmq-data
docker compose -f infra/docker/docker-compose.yml up -d && infra/docker/rabbitmq/provision.sh
```

This discards all local data, broker messages included.

## Verify

- `ServiceDown` clears, and readiness (`/actuator/health/readiness`) reports the database up.
- `reconciliation_cases_unresolved`, `payment_order_mismatches` and
  `participant_generation_mismatches` return to 0 once the cases are worked.
