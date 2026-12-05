# AGENTS.md — Working Agreement for AI Coding Agents

This file is the operating manual for any AI coding agent (Claude Code, Codex, or others) working in this repository. Read it fully before making changes. It is authoritative alongside:

- `PROJECT_SPEC.md` — **what** to build (architecture, requirements, contracts, phases).
- `CODEX_REVIEW.md` — **how work is reviewed** (review protocol, checklists, quality gates).

If these documents conflict, precedence is: explicit human instruction in the current session > `PROJECT_SPEC.md` > `AGENTS.md` > `CODEX_REVIEW.md`. Report any conflict you find instead of silently picking one.

---

## 1. Project in One Paragraph

A portfolio-quality, production-oriented **Distributed Commerce & Order Management Platform**: seven Spring Boot microservices (API Gateway, Identity, Product Catalog, Inventory, Order Management, Payment Simulation, Notification) on Java 21, each owning its own PostgreSQL database, communicating over REST (synchronous) and RabbitMQ (asynchronous). Order placement is coordinated by an **orchestrated saga** with a **transactional outbox**, **idempotent consumers**, **compensating transactions**, and **oversell-proof inventory reservation**. The system is observable (OpenTelemetry, Prometheus, Grafana), secure (JWT + RBAC), thoroughly tested (unit, integration, Testcontainers, API, E2E, concurrency, failure), and must run locally on a **Windows laptop with 8 GB RAM**.

---

## 2. Golden Rules

1. **Work in phases.** Implement only the phase currently in progress (see `PROJECT_SPEC.md` §16). Do not start the next phase until the current phase's exit criteria pass and the human approves.
2. **Plan before code.** For any non-trivial task, state a short plan (files to touch, approach, tests) before editing. Ask when a decision is genuinely ambiguous; otherwise choose the conventional option and say so.
3. **Tests are part of the change.** No production code without tests that exercise it. Bug fixes start with a failing test that reproduces the bug.
4. **Never weaken a test to make it pass.** Do not delete, `@Disabled`, loosen assertions, or add sleeps to hide a failure. Fix the cause or report it.
5. **Verify before claiming done.** Run the relevant build/test commands and report real output. "Should work" is not done.
6. **Respect service boundaries.** A service never reads or writes another service's database, never imports another service's domain classes, and never shares JPA entities. Cross-service interaction happens only through published REST contracts or event contracts.
7. **Stay within scope.** No unrequested features, frameworks, refactors, or dependency upgrades. Note suggestions separately.
8. **No secrets in the repository.** Ever. See §9.
9. **Paid Resource Policy** (identical to `PROJECT_SPEC.md` §1.3):
   - No purchasing additional subscriptions or software licences.
   - No paid cloud infrastructure.
   - Existing Claude Pro and ChatGPT subscriptions may be used.
   - Prefer free, open-source and local tools.
   - Free tiers are acceptable.
   - Any action that could incur additional costs requires explicit human approval.
10. **Mind the memory budget.** Every infrastructure or JVM change must respect the 8 GB RAM constraint (`PROJECT_SPEC.md` §13).

---

## 3. Repository Layout (target)

```
distributed-commerce-platform/
├── AGENTS.md / PROJECT_SPEC.md / CODEX_REVIEW.md / README.md
├── pom.xml                         # Root aggregator + parent (dependency & plugin management)
├── platform/
│   ├── platform-bom/               # Internal BOM pinning all versions
│   ├── common-events/              # Event envelope + event/command contract DTOs ONLY
│   ├── common-web/                 # Error model (RFC 9457), correlation-ID filter, security helpers
│   ├── common-messaging/           # Outbox relay, idempotent-consumer support, RabbitMQ conventions
│   └── common-test/                # Shared Testcontainers configuration and test fixtures
├── services/
│   ├── api-gateway/
│   ├── identity-service/
│   ├── catalog-service/
│   ├── inventory-service/
│   ├── order-service/
│   ├── payment-service/
│   └── notification-service/
├── e2e-tests/                      # REST Assured end-to-end suites against the composed system
├── infra/
│   ├── docker/                     # docker-compose.yml, profiles, init scripts
│   ├── observability/              # otel-collector, prometheus, grafana provisioning + dashboards
│   └── helm/                       # Phase 10 only
├── docs/
│   ├── adr/                        # Architecture Decision Records (NNNN-title.md)
│   ├── diagrams/                   # Mermaid sources
│   └── runbooks/                   # Operational / failure-recovery runbooks
└── .github/workflows/              # CI/CD
```

**Shared libraries must stay thin.** `platform/*` modules hold contracts and cross-cutting plumbing only — never business/domain logic. If you are tempted to put domain code in a shared module, stop and raise it.

### Service internal structure (package-by-feature, ports-and-adapters-lite)

```
com.dcp.<service>/
├── <feature>/
│   ├── api/            # REST controllers, request/response DTOs, mappers
│   ├── application/    # Use-case services, transactions, orchestration
│   ├── domain/         # Entities, value objects, domain rules, state machines
│   ├── persistence/    # Spring Data repositories, JPA-specific code
│   └── messaging/      # Event publishers (via outbox) and consumers
├── config/             # Spring configuration
└── <Service>Application.java
```

Base package: `com.dcp` (Distributed Commerce Platform).

---

## 4. Technology Rules

| Area | Rule |
|---|---|
| Language | Java 21. Use records for DTOs/events, sealed types for closed hierarchies, pattern matching where clearer. Virtual threads may be enabled per service only with an ADR. |
| Framework | Spring Boot latest stable release line, pinned in the parent POM. Spring Cloud release train must be the version officially compatible with that Boot version. |
| Build | Maven only (with Maven Wrapper `mvnw`). No Gradle. All versions in `platform-bom` / root `dependencyManagement` — never version literals in service POMs. |
| Persistence | Spring Data JPA/Hibernate on PostgreSQL. **Flyway owns the schema**: `spring.jpa.hibernate.ddl-auto=validate` in every environment. Never `update`/`create`. |
| Migrations | `src/main/resources/db/migration/V<n>__<description>.sql`. Never edit a migration that has been merged; add a new one. |
| Messaging | RabbitMQ via Spring AMQP. Publish domain events **only through the outbox**. No direct `RabbitTemplate.send` from business code. Queues are durable quorum queues declared centrally with admin-only retry/DLX policies (`PROJECT_SPEC.md` §7.4–§7.5); services never declare topology or choose a queue type; settle failures with `basic.reject`, never `basic.nack` requeue. |
| Sagas | Follow `PROJECT_SPEC.md` §5–§6 exactly: order-state ownership matrix (§5.2.1), final-state semantics (§5.2.3), invariants I1–I9, distinct order/saga/case statuses (§6.2), atomic handoff and generation fencing (§6.2), sequential commit-then-capture, uncertainty rule, failure matrix F1–F39 (§6.6), database-time lease rules (§6.7), reconciliation decision matrices and quarantine/operator recovery (§6.8). `saga_type`, `trigger`, and `target_outcome` are immutable. Every business command carries the active per-order `sagaGeneration` and stable `operationKey`; Inventory and Payment must reject stale generations and persist immutable operation receipts atomically with effects and reply outbox rows. Reconciliation may reconstruct a lost reply only from an exact receipt matching the issued `(orderId, sagaGeneration, sagaId, step, operationKey)` and a consistent post-fence snapshot; aggregate state alone is never proof. A successor must fence both participants and durably record both acknowledgements before issuing business compensation or resolving a fence-only close. An order state may only be changed by its owning active saga or an explicitly specified ownership transfer. Any new state, saga type, command, generation transition, or failure path requires a spec update first. |
| Caching / rate limit | Redis. Cache only read-mostly data with explicit TTLs and eviction on write. |
| Security | Spring Security, JWT (asymmetric signing, RS256 or EdDSA), BCrypt/Argon2 password hashing. |
| API docs | springdoc-openapi; every endpoint documented with schemas and error responses. |
| Mapping | Hand-written mappers or MapStruct (choose one project-wide via ADR). No reflection-based mappers. |
| Lombok | Not used. Prefer records and explicit code. |
| Logging | SLF4J + structured JSON (Logback encoder or Boot structured logging). Never `System.out`. |
| Time | `java.time` only, UTC everywhere. **Database time (`now()`) is authoritative** for every persisted deadline, lease, claim expiry, and expiry timestamp: compute and compare them in SQL, never with JVM time (`PROJECT_SPEC.md` §6.7.1). The injected `Clock` is used only for in-process logic (token issuance/validation, local rate limiters, log timestamps) and deterministic unit tests; `Instant.now()` without a `Clock` is prohibited. |
| Money | `BigDecimal` with explicit scale and `RoundingMode`, plus ISO-4217 currency. Never `double`/`float`. |
| IDs | UUIDs (prefer time-ordered UUIDv7) generated by the application. |



### 4.1 Mandatory Saga-Generation Fencing Protocol

This protocol is a correctness boundary, not an optional implementation detail. The canonical design is `PROJECT_SPEC.md` §§5.2, 6.2, 6.6, 6.8, and 6.9.

1. **Order is authoritative.** `orders.saga_generation` is the authoritative per-order command epoch. The initial `PLACEMENT` saga starts at generation `1` (the order-generation event records `0 → 1`). Every successor or repair saga increments the generation exactly once in the same Order-database transaction that creates the saga or begins the specified fence-only closure. The append-only generation event must record the reason, actor, case, predecessor, and successor as specified.
2. **Every business command is fenced.** Every state-changing Inventory or Payment command carries `orderId`, `sagaId`, `step`, `sagaGeneration`, and the stable `operationKey` persisted on its `saga_step`. Retries retain the same operation key; only an explicitly authorized new refund attempt may use a new refund attempt identity. Do not issue commands from an old, handed-off, completed, suspended, quarantined, or intent-invalid saga. Read-only participant queries must return the participant's accepted generation and version.
3. **Only `FenceOrder` advances a participant.** Inventory and Payment each persist a per-order fence row, including tombstones where no reservation/payment exists. A participant handles a fence under the same row lock used by business commands. It accepts only the authenticated, valid exact-next generation and the specified control-operation identity; same-generation re-delivery is idempotent and returns the recorded fence result/current snapshot. A lower generation is stale; a skipped or otherwise unexpected generation is a conflict. Never advance a generation merely because an ordinary business command carries a larger number.
4. **Fence both participants before successor work.** A successor starts at `FENCE_PARTICIPANTS` and emits the two `FenceOrder` commands. It must durably record both `OrderFenced` acknowledgements and their authoritative post-fence participant snapshots before deriving or issuing business compensation/forward steps. A lost or duplicate acknowledgement is handled by re-issuing the same fence operation for the same generation; do not create a new generation to retry it.
5. **The participant lock resolves races.** If an old-generation business command commits before the fence obtains the participant lock, its effect must appear in the `OrderFenced` snapshot and be compensated by the successor if required. If the fence commits first, the old command must be rejected with no business side effect. A command with a lower generation arriving after the fence is rejected and audited; it is never retried as a business command.
6. **Quarantine is fail-closed.** Invalid, missing, unreadable, or unrecognized saga intent must not produce new business commands or Order-state changes. Preserve raw saga/step history through the specified quarantine procedure. The successor intent is derived from the current order-state owner, not from corrupt saga data. Fence both participants and use only their post-fence snapshots; pre-fence observations are advisory. If the raw saga row cannot be read, freeze the order and follow the database-recovery runbook.
7. **Generation mismatch is not guessed through.** If a participant reports a generation other than the active saga generation or its exact recorded predecessor, open the specified `INTENT_CONFLICT` case, issue no business command, and do not lower or skip a generation. Recovery is audited/manual.
8. **No early terminal resolution.** A successor cannot complete its business target until its participant states satisfy the relevant invariants and the decision matrix. A fence-only `CLOSE` cannot resolve a case until both fence acknowledgements are durable and fresh post-fence queries prove the applicable invariant.
9. **Test interleavings, not just happy paths.** Include deterministic tests for old command vs fence races, stale commands after fencing, lost/duplicate fence acknowledgements (including fence-only close), participant-generation mismatch, process restart, duplicate delivery, and lost replies reconstructed only from exact participant operation receipts. Assert I9 and R12.
10. **Outbox I/O boundary is mandatory.** Claim rows and commit a durable lease in a short database transaction; publish and await RabbitMQ confirms outside every database transaction; then mark published/release/retry in a separate conditional transaction using the claim token. Never hold a database lock or transaction during broker I/O.
11. **Fence publisher authorization is mandatory.** Only `order-service` may publish `inventory.fence` and `payment.fence`; enforce this with per-service RabbitMQ credentials and topic-routing-key write permissions. Participants must not trust the envelope `producer` field as authentication. Test that other service identities cannot publish either fence key.

If an implementation detail appears to conflict with this protocol, stop and report the conflict. Do not invent a shortcut or weaken the fencing rules.

---

## 5. Coding Standards

- **Readable over clever.** Small methods, intention-revealing names, no dead code, no commented-out code.
- **Constructor injection is mandatory.** Dependencies are `private final` fields set through a single constructor (no `@Autowired` needed). **Field injection and setter injection are prohibited** in production code. The only exception is test classes, where framework-managed fields (`@MockitoBean`, `@Container`, `@LocalServerPort`, etc.) are permitted; test classes should otherwise prefer constructor injection.
- **Validation at the edge:** Jakarta Bean Validation on all request DTOs; domain invariants enforced again inside the domain model.
- **Errors:** return RFC 9457 `application/problem+json` via a shared `@RestControllerAdvice`. Never leak stack traces, SQL, or internal class names to clients.
- **Transactions:** `@Transactional` on application-layer methods, not controllers or repositories. Keep transactions short; never make a network call (HTTP, broker) inside a DB transaction — that is what the outbox is for.
- **Concurrency:** any read-modify-write on shared state must use optimistic locking (`@Version`), a conditional `UPDATE ... WHERE`, or an explicit pessimistic lock — and must be covered by a concurrency test.
- **Idempotency:** every message consumer and every non-safe API that may be retried must be idempotent (see `PROJECT_SPEC.md` §8).
- **Null handling:** no `null` returns from public methods; use `Optional` for absent single results and empty collections for none.
- **Logging:** log at boundaries and on state transitions, include business identifiers (`orderId`, `sku`), never log secrets, tokens, passwords, or full card-like data.
- **Configuration:** typed `@ConfigurationProperties` records with validation. No scattered `@Value` strings.
- **Comments** explain *why*, not *what*. Public APIs and non-obvious algorithms get Javadoc.

---

## 6. Commands

All commands are run from the repository root. On Windows, use `mvnw.cmd` in PowerShell/cmd or `./mvnw` in Git Bash.

```bash
./mvnw -q -DskipTests verify                 # compile + static checks
./mvnw test                                  # unit tests (fast, no Docker)
./mvnw verify                                # unit + integration tests (Testcontainers, requires Docker)
./mvnw -pl services/order-service -am verify # one service and its dependencies
./mvnw spotless:apply                        # format code (if Spotless is configured)

docker compose -f infra/docker/docker-compose.yml up -d                          # core infra only
docker compose -f infra/docker/docker-compose.yml --profile services up -d       # + all services
docker compose -f infra/docker/docker-compose.yml --profile observability up -d  # + OTel/Prometheus/Grafana/Jaeger
docker compose -f infra/docker/docker-compose.yml down                           # stop (keep volumes)
```

Test naming / separation: unit tests `*Test.java` (Surefire); integration tests `*IT.java` (Failsafe). E2E suites live in `e2e-tests` and run only via an explicit Maven profile (`-Pe2e`).

> Commands above describe the target state. Until Phase 0 creates the build, they do not exist — do not claim to have run them.

---

## 7. Testing Requirements

Every change must keep the pyramid healthy (details in `PROJECT_SPEC.md` §14):

| Layer | Tooling | Required for |
|---|---|---|
| Unit | JUnit 5, Mockito, AssertJ | Domain logic, state machines, mappers, validators |
| Slice / integration | `@SpringBootTest` / `@DataJpaTest` + Testcontainers (PostgreSQL, RabbitMQ, Redis) | Repositories, migrations, outbox, consumers, security config |
| API | REST Assured / MockMvc | Every endpoint: success, validation errors, authz failures |
| Concurrency | Parallel executors + latches against real PostgreSQL | Inventory reservation, idempotency keys, outbox relay |
| Failure / recovery | Testcontainers + controlled faults | Every failure scenario F1–F39 in `PROJECT_SPEC.md` §6.6: retries, DLQ, compensations, saga timeouts, lease expiry, capture/refund failures, retry exhaustion, reconciliation crashes and duplicates, intent corruption, operator recovery, broker/DB/Redis outages, old-command/fence races, stale-command rejection, lost/duplicate fence acknowledgements, and generation mismatch |
| Intent preservation | Property-based tests (free/OSS library) | Random interleavings of replies, timeouts, crashes, reconciliation runs, fence operations, stale commands, and operator actions never violate invariants I1–I9 or R11–R12 |
| End-to-end | REST Assured against Docker Compose stack | Full order lifecycle: happy path + each failure branch |

Rules:
- **No H2 or embedded substitutes** for PostgreSQL/RabbitMQ/Redis in integration tests — use Testcontainers with the same major versions as Compose.
- Reuse containers across tests (singleton container pattern) to keep runtime and memory low.
- **No `Thread.sleep` for synchronization.** Use Awaitility with explicit timeouts.
- Tests must be deterministic and independent of execution order: inject a fixed `Clock` for in-process time, pass explicit timestamps to domain logic, make database-time deadlines due by writing them relative to the database `now()` in fixtures (never by sleeping), and seed randomness.
- Coverage target: ≥ 80% line coverage on `domain` and `application` packages (JaCoCo). Coverage is a floor, not a goal — meaningful assertions matter more.

---

## 8. Git & Workflow Conventions

- Default branch: `main`. (The local repo currently starts on `master`; rename to `main` during Phase 0 with human approval.)
- Branch naming: `feat/<scope>-<short-desc>`, `fix/...`, `chore/...`, `docs/...`, `test/...`.
- **Conventional Commits:** `feat(order): add saga timeout handling`. Scope = service or module name.
- One logical change per commit; commits must build.
- **Do not commit, push, merge, rebase, or force-push unless the human explicitly asks.**
- Never commit generated artifacts (`target/`), IDE files, `.env`, or local overrides.
- Significant design choices get an ADR in `docs/adr/` (context → decision → consequences).

---

## 9. Security & Secrets

- Secrets come from environment variables (local: `.env` file git-ignored, with a committed `.env.example` containing placeholders only). Kubernetes phase: Kubernetes Secrets via Helm values, never committed real values.
- JWT signing keys: generated locally by a documented script; private key mounted only into the Identity service.
- Passwords hashed with BCrypt (cost ≥ 10) or Argon2id. Never log or return password hashes.
- Validate and bound all input (sizes, page limits, enum values). Use parameterized queries only.
- Principle of least privilege: each service uses its own PostgreSQL role (own database only) and its own RabbitMQ user (own queues/exchanges only).
- **Service-to-service calls are always authenticated** from Phase 1 onward: OAuth2 client-credentials service tokens with `SERVICE` role, per-call scopes, and audience (`PROJECT_SPEC.md` §9.2). Never add an unauthenticated internal endpoint, and never forward a user token to an `/internal/**` endpoint.
- **Login protection must never silently turn off.** Account lockout lives in PostgreSQL; Redis-backed throttling and rate limiting fall back to local in-memory limiters when Redis is unavailable (`PROJECT_SPEC.md` §9.3).
- Dependencies: no libraries with known critical CVEs; CI runs dependency scanning (OWASP Dependency-Check or Trivy, free).

---

## 10. Definition of Done (per task)

A task is done only when **all** hold:

- [ ] Implements the requested behavior and nothing extra.
- [ ] Code compiles; `./mvnw verify` passes for affected modules (output reported).
- [ ] New/changed behavior covered by tests at the right layers, including at least one failure path.
- [ ] Flyway migration added for any schema change; `ddl-auto=validate` passes (a missing or incompatible migration is a BLOCKER).
- [ ] Saga/state-machine changes match `PROJECT_SPEC.md` §5–§6; every affected failure scenario has a recovery test; generation-fence and stale-command behavior is tested where applicable.
- [ ] No new cost incurred; Paid Resource Policy respected.
- [ ] OpenAPI annotations updated for API changes; event contract docs updated for event changes.
- [ ] Logs, metrics, and trace propagation in place for new flows.
- [ ] No secrets, no TODOs without a linked issue, no disabled tests.
- [ ] Docs (README / ADR / runbook) updated where behavior or operations changed.
- [ ] Self-review against `CODEX_REVIEW.md` checklist completed; known limitations stated.

---

## 11. Prohibited Actions

- Sharing a database or schema between services, or cross-service SQL/JPA access.
- Publishing events outside the outbox, or calling remote services inside a DB transaction; holding a database transaction/row lock open while an outbox relay waits for RabbitMQ; or allowing stale claim owners to complete a newer outbox claim.
- Two-phase commit / XA transactions.
- `ddl-auto=update|create|create-drop` outside throwaway unit tests.
- Disabling security filters, CSRF reasoning shortcuts without justification, or `permitAll()` on non-public endpoints.
- Committing secrets, real credentials, or private keys.
- Purchasing subscriptions or licences, using paid cloud infrastructure, or taking any action that could incur additional cost without explicit human approval (Paid Resource Policy, §2 rule 9). Adding dependencies with incompatible licences.
- Field or setter injection in production code.
- Changing an order's state from a saga type that does not own it; allowing two active sagas for one order; encoding reconciliation as an order state; updating `saga_type`, `trigger`, or `target_outcome` after creation; or adding any path (retry, reply handler, reconciliation, operator action) that lets a `CANCELLATION` or `REFUND` saga reach `CONFIRMED`. Also prohibited: reconstructing command success from aggregate state without an exact participant operation receipt, or accepting a receipt whose order, generation, saga, step, operation key, command type, or resulting state does not match the issued step. Also prohibited: issuing a business command without the active `sagaGeneration`; accepting a stale generation; advancing a participant generation except through an authenticated exact-next-generation `FenceOrder`; lowering or skipping a generation; issuing successor compensation before both participant fence acknowledgements are durable; resolving a fence-only `CLOSE` before both acknowledgements and fresh post-fence invariant checks; or issuing any payment/inventory command derived from invalid saga intent (quarantine first, `PROJECT_SPEC.md` §6.8.8).
- Schema changes without a Flyway migration, or editing a merged migration.
- Destructive commands (`git reset --hard`, `git push --force`, `docker system prune -a`, volume deletion) without explicit human approval.
- Rewriting these three governance documents without being asked.

---

## 12. Communication Protocol

When reporting back after a task, include:

1. **Summary** — what changed and why (1–3 sentences).
2. **Files changed** — grouped by module.
3. **Verification** — exact commands run and their real results (pass/fail counts).
4. **Deviations** — anything that differs from the spec or plan, and why.
5. **Open issues / risks** — known limitations, follow-ups, questions for the human.
