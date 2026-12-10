# ADR-0012: Kubernetes deployment with Helm

- **Status:** Accepted (Phase 10, 2026-12-10; implements `PROJECT_SPEC.md` §16 Phase 10: "Helm
  charts (per-service + umbrella), probes, resources, config/secrets, NetworkPolicies, local kind
  deploy"; exit criterion "`helm lint` clean; smoke test on local kind")
- **Scope:** `infra/helm/dcp-service` (library-style service chart), `infra/helm/dcp` (umbrella
  chart and its values profiles), `infra/helm/sync-files.sh` and `infra/helm/kind-smoke.sh`, plus
  the `helm` and `kind` CI jobs (ADR-0011).

## Context

The seven services share one shape: a Spring Boot jar in the common image (ADR-0011), one HTTP
port, actuator liveness and readiness groups (ADR-0010), environment configuration, a few secrets,
and fixed peers (the data stores, Identity's JWKS, and the services allowed to call it). Compose
already encodes the topology, the broker provisioning (ADR-0003) and the database init script.
The chart has to reuse those, not fork them. It must also run on a laptop whose Docker VM has
about 2.3 GiB, and describe a production deployment that the project will never actually run
(no paid resources, §1.3).

## Decision

### 1. One service chart, aliased seven times

`dcp-service` renders a Deployment, Service, ServiceAccount, and optionally a PodDisruptionBudget,
HorizontalPodAutoscaler and NetworkPolicy for one service. The umbrella chart `dcp` depends on it
seven times through `alias` (`identity-service`, `catalog-service`, …), each with an
`<alias>.enabled` condition. `fullnameOverride` keeps the Compose DNS names (`identity-service`,
`postgres`, `rabbitmq`), so the same URLs work in both environments.

Service `env` values are rendered with `tpl` against the umbrella's `global`. Host names, the
issuer URL, the key id and the tracing endpoint are therefore defined once, and a profile changes
them in one place.

Every pod runs hardened:

- `runAsNonRoot` as 10001, `readOnlyRootFilesystem`, all capabilities dropped,
  `seccompProfile: RuntimeDefault`;
- an `emptyDir` for `/tmp`, and no service-account token mounted;
- liveness, readiness and startup probes on the actuator groups;
- topology spread across nodes;
- `JAVA_TOOL_OPTIONS` sized for each container limit.

### 2. Data stores in-chart for local, external for production

`values.yaml` runs single-node PostgreSQL, RabbitMQ and Valkey StatefulSets/Deployments with the
images, users and settings of Compose:

- PostgreSQL runs as uid 70, with the same `postgres-init.sh` creating six databases and roles.
- RabbitMQ runs as uid 100/101, with the same `rabbitmq.conf` and its 320 MiB watermark.
- Valkey runs as uid 999/1000, with a password.

The stores are hardened like the services: non-root, all capabilities dropped, seccomp, and a
read-only root filesystem. Writes go only to the data volume and small `emptyDir`s (`/tmp`,
PostgreSQL's socket directory, RabbitMQ's log directory). The CI Trivy scan (KSV-0014) enforces
the read-only root.

`values-prod.yaml` disables all three and points `global.*.host` at managed services: PostgreSQL
with point-in-time recovery, a three-node RabbitMQ cluster whose `quorum_cluster_size = 3`
replicates every quorum queue (§7.5), and managed Valkey.

### 3. Broker provisioning as a per-revision Job

RabbitMQ topology and least-privilege users come from `files/topology.json` and
`files/access-control.json`. These are the same files `provision.sh` uses in Compose;
`sync-files.sh --check` (run in CI) fails if the copies drift.

A Job named `rabbitmq-provisioning-r<revision>` drives the management HTTP API:

- it imports the definitions;
- it creates or updates each service user with its permissions and topic permissions;
- it deletes `guest`;
- it runs from a pinned `curl` image, with credentials passed only through a netrc file and stdin.

It is a regular resource, not a Helm hook. A post-install hook combined with `--wait` deadlocks,
because the services' readiness depends on the broker users the hook would create. Naming it per
revision makes every upgrade re-provision without immutable-Job conflicts.

### 4. Secrets

`dcp-secrets` holds every password and client secret. With `secrets.create: true`, the chart
generates each missing value once with `randAlphaNum`. It reads existing values with `lookup` so
upgrades never rotate them, and it keeps the Secret on uninstall (`helm.sh/resource-policy: keep`).

With `secrets.create: false` (production), the Secret must already exist under the same name and
keys, from External Secrets, Sealed Secrets or a vault. Identity's RSA signing key is always
created outside the chart (`dcp-jwt-signing-key`), because a chart-generated private key would
sit in Helm's release history.

### 5. NetworkPolicies: default deny plus explicit edges

The umbrella installs a namespace-wide deny for ingress and egress. Each component then admits
only its edges:

- DNS for every pod;
- each service to its own database, the broker and Valkey;
- callers listed in `ingressFrom` (for example, Identity's JWKS is reachable from every service;
  catalog only from the gateway and order);
- the gateway, from the ingress controller.

Peers are looked up by alias. If a peer is disabled, the helper emits a selector that matches
nothing instead of an empty selector, which would match everything. Production adds CIDR egress
to the managed stores and ingress from Prometheus.

### 6. Values profiles

| File | Purpose |
|---|---|
| `values.yaml` | full single-cluster configuration, all seven services and in-cluster stores |
| `values-prod.yaml` | overlay: managed stores, GHCR images, 2–6 replicas with HPA and PDB, TLS ingress, external secrets, CIDR egress |
| `values-ci.yaml` | all seven services, one replica, a long startup budget (GitHub runner, 16 GB) |
| `values-local.yaml` | laptop smoke: stores, Identity and the gateway, small JVMs (`-Xmx160m`), fits a ~2.3 GiB Docker VM |

### 7. Smoke test

`kind-smoke.sh [values]` does the following:

- creates a one-node kind cluster with its kubeconfig in a temporary file;
- optionally caps the node container's memory (`KIND_NODE_MEMORY`), so an out-of-memory event on
  a shared Docker VM kills only the smoke's pods;
- builds and loads the images of the enabled services;
- installs with `--wait` and waits for the provisioning Job.

Then, through the gateway, it checks that:

- a customer can register (202) and the administrator can log in (200);
- an authenticated call returns 200, and the same call without a token returns 401;
- Identity's outbox drains, which proves the provisioned broker user and permissions work;
- a product can be created and read, when catalog is enabled.

Last, from inside the gateway pod, it checks that Valkey is reachable and PostgreSQL is not. That
proves kindnet enforces the policies. CI runs it with `values-ci.yaml` on every push to `main`.

Locally (2026-12-10, kind v0.33.0, node v1.37.0, `KIND_NODE_MEMORY=2000m`) the profile was ready in
95–125 s and the smoke passed. With a 1600m cap the pods became ready, but the API server then
stalled (TLS handshake timeouts) under the control plane plus the profile, so 2000m is the
documented minimum, and the script retries transient `kubectl` failures after the install.

## Consequences

- One template change applies to all seven services. A service that needs something unusual adds
  it through `extraEgress`/`extraIngress`, `secretFiles` or `env`, not a forked template.
- The in-chart stores are single-replica and are for development only. A RabbitMQ or PostgreSQL
  pod restart is an outage that the sagas, deadlines and reconciliation absorb (§6.6). Production
  must use the external profile.
- The laptop profile omits four services, so the local smoke proves the chart mechanics, not the
  sagas. The full seven-service install and the E2E suite run in CI.
- Rotating `dcp-secrets` is manual: edit the Secret, then restart the pods (runbook
  `key-and-secret-rotation.md`). The chart deliberately never rotates them.
