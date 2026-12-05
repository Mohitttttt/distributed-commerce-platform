# Distributed Commerce & Order Management Platform

A Java 21 / Spring Boot microservices platform for placing, cancelling and refunding orders with
**orchestrated sagas**, a **transactional outbox**, and **RabbitMQ quorum queues** with
broker-managed retry, designed to run entirely on one **8 GB laptop** (Docker capped at 4 GB).

> **Status: Phase 0 (Foundation) complete.** The infrastructure, messaging topology, broker
> security and their verification are implemented and tested. The business services
> (`services/*`) are skeletons; Phases 1–10 in [`PROJECT_SPEC.md`](PROJECT_SPEC.md) §16 build them.

## Architecture

```mermaid
flowchart LR
    Client([Client]) --> GW[API Gateway]
    GW --> ID[Identity]
    GW --> CAT[Catalog]
    GW --> INV[Inventory]
    GW --> ORD[Order<br/>saga orchestrator]
    GW --> PAY[Payment]
    GW --> NOT[Notification]

    ORD <-- commands / replies --> MQ[(RabbitMQ<br/>quorum queues)]
    INV <-- commands / replies --> MQ
    PAY <-- commands / replies --> MQ
    CAT -- product events --> MQ
    MQ -- domain events --> NOT

    subgraph PG[PostgreSQL: one instance, six databases, one owner role each]
      DBID[(identity_db)]; DBC[(catalog_db)]; DBI[(inventory_db)]
      DBO[(order_db)]; DBP[(payment_db)]; DBN[(notification_db)]
    end
    GW --- VK[(Valkey)]
```

- **Sagas, not 2PC.** The order service orchestrates placement, cancellation and refund; every
  command carries a monotonic `sagaGeneration`, and participants reject stale ones
  ([ADR-0002](docs/adr/0002-architecture-microservices-orchestrated-sagas.md)).
- **At-least-once messaging, effectively-once processing:** transactional outbox, publisher
  confirms, idempotent consumers.
- **Broker-managed retry** ([ADR-0003](docs/adr/0003-quorum-queues-and-broker-managed-retry.md)):
  consumers only settle (`ack` / `reject`). The broker retries after 2, 4, 6 and 8 s, dead-letters
  after the 5th delivery, and never drops a dead letter (at-least-once DLX).
- **Least-privilege broker security:** one RabbitMQ user per service with anchored regex
  permissions and explicit topic permissions on every exchange; only the order service may send
  saga commands; passwords reach `rabbitmqctl` on standard input only.

### Message flow and failure handling

```mermaid
flowchart LR
    P[Producer outbox relay] -- publish + confirm --> X{{commerce.commands}}
    X --> Q[inventory.commands.q<br/>quorum, delivery-limit 4]
    Q -- deliver --> C[Consumer]
    C -- ack --> Done([done])
    C -- "reject requeue=true<br/>(transient)" --> Q
    C -- "reject requeue=false<br/>(permanent)" --> DLX{{commerce.dlx}}
    Q -- "5th delivery failed" --> DLX
    DLX --> DLQ[inventory.commands.q.dlq<br/>admin-only replay]
```

## Memory budget (verified)

| Container | Limit | Measured |
|---|---|---|
| PostgreSQL 18 | 384 MiB | 44 MiB idle |
| RabbitMQ 4.4.1 | 512 MiB | 91–101 MiB idle; **176 MiB peak** under the full messaging test suite |
| Valkey | 64 MiB | 4 MiB idle |
| **Infrastructure total** | **960 MiB** | inside the 4 GB WSL2 VM cap |

The RabbitMQ figures come from gate G7 of ADR-0003: `docker stats` sampled every ~6 s through the
whole integration run, with the test broker under the same 512 MiB limit as Compose. The load
included filling a queue to its 32 MiB byte cap and another to its 20 000-message cap. The
broker's memory watermark is 320 MiB; it was never approached.

### Broker behaviour verified on RabbitMQ 4.4.1 (ADR-0003 gates)

| Gate | Verified |
|---|---|
| G1 | Exactly 5 deliveries for `delivery-limit = 4`, with linear 2/4/6/8 s delays, then DLQ (`delivery_limit`) |
| G2 | Full queue → negative publisher confirm (count and byte limit); one-message overshoot observed and pinned |
| G3 | Dead letters held, not lost, while the DLQ is full or unroutable; released ~160 s after recovery |
| G4–G6 | Version and feature flags, effective policies, single Raft member, 128 KiB message cap enforced |
| G7 | Memory well inside the container limit (above) |

## Quick start (Windows + Docker Desktop/WSL2, Linux, macOS)

Prerequisites: JDK 21, Docker with Compose v2. Git Bash on Windows for the provisioning script.

```bash
# 1. Build and run all static tests
./mvnw verify -DskipITs          # Windows PowerShell: .\mvnw.cmd verify -DskipITs

# 2. Configure local secrets (git-ignored); use printable-ASCII values only
cp .env.example infra/docker/.env   # then replace every <replace-me>

# 3. Start the infrastructure (Postgres, RabbitMQ, Valkey) and provision the broker
docker compose -f infra/docker/docker-compose.yml up -d
infra/docker/rabbitmq/provision.sh  # idempotent: topology, policies, per-service users

# 4. Broker integration tests (Testcontainers; ~10 min, needs Docker)
./mvnw -pl platform/common-messaging verify

# 5. Stop (keeps data volumes)
docker compose -f infra/docker/docker-compose.yml down
```

**Memory tips (8 GB hosts).** Set `memory=4GB` in `%UserProfile%\.wslconfig` so the Docker VM
cannot starve Windows. Run the infrastructure alone (about 1 GB) while developing; see
`PROJECT_SPEC.md` §13 for which service sets fit together.

## Repository layout

```
platform/   common-events, common-messaging, common-web, common-test, platform-bom
services/   api-gateway, identity, catalog, inventory, order, payment, notification
infra/docker/   Compose stack, Postgres init, RabbitMQ conf/topology/ACL/provisioning
docs/adr/   architecture decision records
```

## Documentation

- [`PROJECT_SPEC.md`](PROJECT_SPEC.md): full specification and delivery phases
- [ADR-0001](docs/adr/0001-technology-versions-and-dependency-management.md) versions,
  [ADR-0002](docs/adr/0002-architecture-microservices-orchestrated-sagas.md) architecture,
  [ADR-0003](docs/adr/0003-quorum-queues-and-broker-managed-retry.md) messaging
