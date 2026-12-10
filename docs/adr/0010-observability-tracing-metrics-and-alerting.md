# ADR-0010: Observability: tracing through the outbox, §10 metrics, dashboards and alerts

- **Status:** Accepted (Phase 7, 2026-12-06; implements `PROJECT_SPEC.md` §10 and the Phase 7 exit
  criterion "one trace spans gateway→order→inventory→payment; dashboards and alerts provisioned")
- **Scope:** `common-messaging` (trace context and MDC across RabbitMQ, outbox and inbox metrics);
  every service's tracing, logging, metrics and health configuration; the Compose `observability`
  profile (OTel Collector, Jaeger, Prometheus, Grafana) under `infra/docker/observability/`.
  Resolves ADR-0001 open question Q2.

## Context

§10 asks for OpenTelemetry with W3C propagation across HTTP **and RabbitMQ**, OTLP export through a
collector to Jaeger, structured JSON logs with fixed fields, a named list of business metrics,
five dashboards and eleven alert conditions as code, and liveness/readiness groups. The technology
table leaves one choice open: the OpenTelemetry Java agent or the Micrometer Tracing bridge (Q2).

Two properties of this codebase shape the answer:

- Nothing publishes to RabbitMQ from a request thread. A handler writes an `outbox_message` row in
  its business transaction, and a relay thread publishes it later (ADR-0005). An agent that
  instruments `RabbitTemplate` would start a new trace on the relay thread: the request's context is
  gone by then.
- The inbox consumes with a plain listener container and `InboxDispatcher` (ADR-0006). Spring AMQP's
  own observation would wrap the listener, but it cannot see which handler ran, whether the message
  was a duplicate, or how it was settled.

The memory budget (§13) also matters: the agent costs roughly 30–60 MB of extra heap and metaspace
per JVM, and seven JVMs run beside the containers on an 8 GB machine.

## Decision

### 1. Micrometer Tracing on the OpenTelemetry bridge (Q2)

Each service depends on Boot's `spring-boot-starter-opentelemetry`, with its version managed by
Boot 4.2.0. It brings Micrometer Tracing 1.8.0, the OTel bridge and the OTLP exporter on
OpenTelemetry 1.68.0. There is no agent and no version literal in a module POM.

- HTTP server and client spans come from Spring's observations: MVC, WebFlux in the gateway, and
  the Boot-built `RestClient.Builder` used by order-service's participant clients.
- W3C `traceparent` is injected and extracted on every hop.
- Sampling is `${DCP_TRACING_SAMPLING_PROBABILITY:1.0}`, so 100 % locally.
- Export is off unless `DCP_TRACING_EXPORT_ENABLED=true`. Tests and an IDE run without the
  collector therefore produce no export errors.
- The endpoint is `${OTEL_EXPORTER_OTLP_TRACES_ENDPOINT:http://localhost:4318/v1/traces}`.
- OTLP metric and log export are off. Prometheus scrapes metrics, and logs go to stdout.

### 2. Trace context through the outbox (common-messaging)

`MessageTracing` is a small interface in common-messaging. `MicrometerMessageTracing` implements it
over the Micrometer `Tracer` and `Propagator`. `MessageTracingAutoConfiguration` provides a no-op
when there is no tracer, or when the tracer is `Tracer.NOOP`.

1. **Write.** `OutboxWriter.append` stores the current span's `traceparent` twice: in the
   envelope's `traceparent` field (already part of the §7.2 envelope) and in the row's `headers`
   jsonb. Both are written in the business transaction, so the context is durable with the message.
2. **Publish.** For each message, the relay opens a `PRODUCER` span named `publish <routing key>`,
   continued from the stored `traceparent`. It carries `messaging.system`,
   `messaging.destination.name`, `messaging.rabbitmq.destination.routing_key` and
   `messaging.message.type`. The span stays open until the publisher confirm (or its timeout)
   decides the outcome. It is tagged `messaging.outcome` (`routed`, `unroutable`, `failed` or
   `ambiguous`), and anything but `routed` is recorded as the span's error. The AMQP
   `traceparent` header is the producer span, so the consumer's parent is the publish rather than
   the original request.
3. **Consume.** `InboxDispatcher.process` opens a `CONSUMER` span named `receive <routing key>` from
   the header. It tags the consumer group and the settlement as `messaging.outcome` (ack, retry or
   reject). The handler runs inside the span, so any message it writes continues the trace.
4. **Logging context.** While a handler runs, the MDC carries `correlationId` and `messageId` from
   the envelope. They are removed afterwards.

As a result, one trace runs from gateway to order, then over the broker to inventory and payment,
and back through the replies. The order saga's commands are written from consumer spans, so they
stay in the same trace.

`MessageTracingIT` checks this with a real OpenTelemetry SDK (in-memory exporter), PostgreSQL and
the provisioned broker:

- one trace id across request, producer and consumer spans;
- the producer's parent is the request, and the consumer's parent is the producer;
- the handler's own outbox row carries the consumer span as its parent;
- the MDC holds the envelope's correlation id during the handler and is cleared afterwards;
- with no tracer, nothing is written.

### 3. Structured logs

`logging.structured.format.console: ${DCP_LOG_FORMAT:logstash}` writes one JSON object per line.

- `service` is added from `spring.application.name`.
- `@timestamp` is renamed to `timestamp`, and `logger_name` to `logger`.
- Boot's Micrometer Tracing integration puts `traceId` and `spanId` in the MDC.
- The correlation id is set in the MDC by `common-web`'s `CorrelationIdFilter` on HTTP and by the
  inbox on AMQP. Both MDC values are emitted as top-level fields.
- `DCP_LOG_FORMAT=` (empty) switches back to plain text for local reading.

### 4. Metrics: the §10 names

Existing counters were renamed to the names §10 gives. Prometheus adds `_total` to counters and
`_seconds` to timers.

| §10 metric | Source |
|---|---|
| `orders_created_total`, `orders_completed_total{status}` | `OrderService`, saga completion (not repairs) |
| `saga_duration_seconds{saga_type,outcome}` | timer from `saga_instance.started_at` to completion |
| `saga_compensations_total{reason,step}`, `saga_step_reissues_total{step}` | `SagaEngine` (was `order_saga_commands_reissued`) |
| `saga_handoffs_total{trigger}`, `saga_quarantines_total` | renamed from `order_saga_handoffs`, `order_sagas_quarantined` |
| `saga_fence_operations_total{participant,outcome}` | accepted, rejected, mismatch, deadline_passed |
| `saga_fence_duration_seconds{participant}` | from the saga's start to each fence acknowledgement |
| `reconciliation_cases_opened_total{reason,saga_type}`, `reconciliation_runs_total{outcome}` | renamed from `order_saga_cases_opened`, `order_reconciliation_runs` |
| `reconciliation_cases_unresolved{status}` | gauge, `reconciliation_case` rows that are OPEN, CLAIMED or AWAITING_OPERATOR |
| `participant_generation_mismatches` | gauge, unresolved `INTENT_CONFLICT` cases (see below) |
| `payment_order_mismatches` | gauge read at scrape time: orders with an unresolved case opened as `INVARIANT_VIOLATION`, or an active `INVARIANT_REPAIR` saga (see below) |
| `stale_saga_commands_rejected_total{participant,command}` | renamed from `inventory_stale_commands`, `payment_stale_commands` |
| `inventory_reservation_failures_total{reason}`, `inventory_reservations_expired_total` | every failed-reservation reply, by reason |
| `outbox_pending_messages`, `outbox_publish_lag_seconds` | gauges on the pending partial index; lag is the age of the oldest unpublished row |
| `messages_consumed_total{queue,consumer,type,outcome}`, `idempotent_duplicates_total{consumer,type}` | `InboxDispatcher` (was `inbox_messages`) |
| `dlq_messages{queue}` | Prometheus recording rule over RabbitMQ's `rabbitmq_detailed_queue_messages` for `*.dlq` |
| `rate_limit_rejections_total{route}` | gateway route id, identity throttle scope; the `limiter` and `store` tags are kept |
| `rate_limiter_fallback_active`, `login_lockouts_total` | existing |
| `payment_outcomes_total{operation,status}` | authorize, capture, void, refund (was three separate counters) |

Notes on the less obvious rows:

- **`participant_generation_mismatches`.** A participant that reports a generation other than the
  saga's is never guessed through (AGENTS.md rule 7). It opens exactly one kind of case,
  `INTENT_CONFLICT`. The number of those cases still unresolved is therefore the number of
  mismatches waiting for a decision, and it returns to zero once they are resolved. A counter would
  never come down.
- **`payment_order_mismatches`.** The invariant sweep excludes an order once it has an unresolved
  case or an active saga, so a count of the last pass's findings would fall to zero, and clear the
  critical alert, while the mismatch still stood. The gauge therefore counts outstanding mismatches
  from the database. A case counts by the reason in its append-only `OPENED` event, because a
  refused or failed `CLOSE` relabels it `INTENT_CONFLICT` while the violation remains.
  `ReconciliationIT` asserts that it stays up across a later empty pass and the relabelling, and
  drops when the repair completes or `CLOSE` proves the invariant.
- **Gauges that query the database.** These run at scrape time on indexed predicates. A failed
  query reports `NaN` for that scrape, not a stale value.
- **`dlq_messages`.** This is broker state, so it comes from the broker's own Prometheus endpoint.
  Scraping `queue_coarse_metrics` for vhost `dcp` keeps the series count small.

`http.server.requests` publishes percentile histograms, so the dashboards can show p95 latency.

### 5. Dashboards and alerts as code

All of this lives in `infra/docker/observability/`.

- **Grafana provisioning.** Prometheus and Jaeger data sources, plus the five §10 dashboards:
  platform overview (RED per service), order saga funnel and reconciliation, messaging health,
  security, and JVM/resources. The UI cannot change them.
  - Grafana is loopback-only and has anonymous **Viewer** access. The login form and basic auth are
    disabled. No admin credential is needed, so none can be left at a default or leaked.
- **Prometheus `rules.yml`.** Fourteen rules: the `dlq_messages` recording rule and every §10 alert,
  plus the warning §6.7.2 requires on an `INSUFFICIENT_LEASE` handoff.
  - DLQ not empty.
  - Outbox lag above 60 s for 2 minutes.
  - An unresolved case for 5 minutes (warning). Any `AWAITING_OPERATOR` case is critical at once.
  - `payment_order_mismatches > 0` and `participant_generation_mismatches > 0`.
  - More than 3 stale-command rejections in 10 minutes.
  - A fence deadline passed.
  - Any reservation expiry.
  - Rate-limiter fallback active for 1 minute.
  - 5xx share above 5 % for 5 minutes.
  - Service down.
- **`rules_test.yml`.** promtool unit tests in which every alert fires on its condition and stays
  silent before its `for` duration.

### 6. Health groups

- **Readiness** is `readinessState,db,rabbit` in every service except the gateway.
- **The gateway's readiness** is `readinessState` alone. It has no database. Valkey is not part of
  readiness, because the rate limiter falls back to local limits (ADR-0004), and failing readiness
  would turn a degraded limiter into an outage.
- **Liveness** is `livenessState` alone, so a database outage never restarts a pod.

### 7. Runtime

The Compose profile `observability` runs four containers. Each is pinned by tag and by the registry
index digest, verified on 2026-12-06. Limits follow §13:

| Container | Image | Limit |
|---|---|---|
| Collector | `otel/opentelemetry-collector:0.166.0` (core distribution) | 128M |
| Jaeger v2 | `jaegertracing/jaeger:2.20.0`, in-memory storage, `max_traces: 5000` | 128M |
| Prometheus | `prom/prometheus:v3.16.0`, 2-day / 256 MB retention | 192M |
| Grafana | `grafana/grafana:12.4.16` | 256M |

The four limits sum to 704 MiB, the §13 total.

**Grafana and Jaeger limits rebalanced (approved 2026-12-07).** §13 lists Grafana at 128M and Jaeger
at 256M. Measured on this stack:

- Grafana 13.3.2 never served HTTP at 128M. Over 10 minutes it sat at its 0.5-CPU limit with memory
  sawing between 62 and 101 MiB. At 256M it was OOM-killed while building its in-memory dashboard
  search index.
- Grafana 12.4.16 also never became ready at 128M.
- Grafana 12.4.16 at 256M and 1 CPU is healthy in 27 s and holds about 190 MiB with every
  dashboard provisioned.
- Jaeger used 12 MiB.

Grafana is therefore pinned to 12.4.16 at 256M and 1 CPU, and Jaeger is limited to 128M with
`max_traces: 5000`, inside the range §13 allows. The total stays at 704 MiB. `GOMEMLIMIT` keeps each Go runtime below its limit, and the
collector's `memory_limiter` refuses data before the container would be killed. Nothing is
persisted.

**Jaeger is pinned to 2.20.0 (verified 2026-12-08).** Jaeger 2.21.0 removed four endpoints of its
internal HTTP JSON API (`GET /api/services`, `/api/operations`, `/api/services/{service}/operations`
and trace search `GET /api/traces`; jaegertracing/jaeger#9260) in favour of `api_v3`. The Jaeger
data source bundled with Grafana 12.4.16 still calls `/api/services`. Against 2.23.0, Grafana's data
source health check failed with `404 Not Found`, so traces could not be searched from Grafana.
Against 2.20.0 it reports "Data source is working" and opens a 45-span trace. 2.20.0 is the last
release before the removal. Move to a later Jaeger only together with a Grafana whose Jaeger data
source uses `api_v3` and that fits the 256M budget above.

The collector image has no shell or HTTP client, so it has no container health check. Its
`health_check` extension answers on `:13133` inside the network.

### 8. Exit test: one trace across the services (2026-12-08)

Six packaged services run on the host against the Compose stack with the `observability` profile:
identity, catalog, inventory, payment, order and the gateway. Each has
`JAVA_TOOL_OPTIONS="-Xmx256m -XX:MaxMetaspaceSize=192m -XX:+UseSerialGC"`.
`DCP_TRACING_EXPORT_ENABLED=true`. The test:

1. creates a product as an admin and restocks it;
2. registers a customer and places an order through the gateway;
3. polls until the order is `CONFIRMED`;
4. searches Jaeger for the gateway's `POST /api/v1/orders` trace.

Result: trace `1e0fae0d4c213a0ab4f6b64a3a084064` with 45 spans across `api-gateway`,
`catalog-service`, `order-service`, `inventory-service` and `payment-service`. Besides the HTTP spans,
it holds every saga step as a `publish`/`receive` pair: fence, reserve, authorize, commit, capture and
`order.confirmed`. Grafana fetched the same trace through its Jaeger data source. All five dashboards
and the 14 Prometheus rules were loaded, and every running service's scrape target was up.

**Metaspace.** The first run used `-XX:MaxMetaspaceSize=128m`, and identity-service failed its first
JWKS request with `OutOfMemoryError: Metaspace`. Measured with `jcmd VM.metaspace` after the test,
identity-service and catalog-service each use about 129 MB. Forty further login and product-listing
rounds added less than 0.5 MB, so this is warm-up, not a leak. The other four services use 73–77 MB.
The cap is therefore 192m. It is a ceiling, not a reservation: a service that needs 75 MB still
commits 75 MB.

Measured after the test:

| Process | Working set | Private (committed) |
|---|---|---|
| identity-service | 136 MiB | 408 MiB |
| catalog-service | 159 MiB | 406 MiB |
| order-service | 143 MiB | 321 MiB |
| api-gateway | 110 MiB | 321 MiB |
| inventory-service | 105 MiB | 307 MiB |
| payment-service | 91 MiB | 307 MiB |
| Postgres / RabbitMQ / Valkey | 93 / 133 / 12 MiB | limits 384 / 512 / 64 MiB |
| Collector / Jaeger / Prometheus / Grafana | 95 / 18 / 53 / 184 MiB | limits 128 / 128 / 192 / 256 MiB |

The six JVMs together commit about 2.0 GiB but keep about 0.74 GiB resident. Windows pages out what
an idle JVM is not using.

## Consequences

- **The trace survives the asynchronous boundary.** No extra table or column is needed: the
  envelope and headers fields of ADR-0005 already existed. A message written before this change has
  no `traceparent`. It starts a new trace when published, which is harmless.
- **Spans are created where the outcome is known.** The producer span records unroutable, failed and
  ambiguous publishes as errors, and the consumer span carries the settlement.
- **Names and tags are now a contract.** Renames in this ADR are reflected in tests (for example
  `NotificationMessagingIT` reads `messages_consumed`) and in ADR-0006. A future rename must update
  the dashboards and `rules.yml`, and `rules_test.yml` catches a broken alert expression.
- **The database gauges are cheap.** Each is one indexed count per scrape. With several instances,
  each reports the same table-level value, so dashboards and alerts use `max` or `sum by (service)`
  over instances of one service as appropriate.
- **Grafana is read-only and unauthenticated on loopback.** This is local tooling. A shared
  deployment (Phase 10) must put real authentication in front of it.
- **Trade-off accepted.** Without the agent, libraries Spring does not observe are not traced. JDBC
  statements are the main one. Saga steps are already visible through the messaging spans, and JDBC
  tracing can be added later through a Micrometer-observed `DataSource` if needed.
