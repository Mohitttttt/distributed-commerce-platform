# ADR-0011: CI pipeline and container images

- **Status:** Accepted (Phase 9, 2026-12-10; implements `PROJECT_SPEC.md` §15 and the Phase 9 exit
  criterion "green pipeline on `main`; no unapproved paid usage")
- **Scope:** `.github/workflows/ci.yml`, `infra/docker/service/Dockerfile`, `.dockerignore`, the
  Compose `services` profile in `infra/docker/docker-compose.yml`, `infra/ci/make-env.sh`, and the
  `coverage` Maven profile in the root `pom.xml`.

## Context

§15 asks for a PR workflow (build, unit and Testcontainers tests, JaCoCo, dependency scan, image
build without push) and a main workflow that adds the E2E suite against Docker Compose. It forbids
paid usage without approval (§1.3), long-lived secrets beyond `GITHUB_TOKEN`, and unpinned actions.
Until now every service ran from `./mvnw spring-boot:run` on the host; there were no images.

## Decision

### 1. One Dockerfile for every service

`infra/docker/service/Dockerfile` takes `--build-arg SERVICE=<name>` and copies the jar that
`./mvnw package` already built. Building inside Docker would repeat the Maven build seven times
(and need the Maven cache inside the build), so the image only packages.

- **Base:** `eclipse-temurin:21…-jre-noble`, pinned by digest: a JRE, no JDK or build tools.
- **Layers:** Spring Boot's `jarmode=tools extract --layers`, so dependency layers are reused
  between builds and pulls.
- **OS patches:** `apt-get upgrade` at build time applies Ubuntu security fixes published after
  the pinned base was built (glibc in 24.04 at the time of writing). The JRE stays pinned by
  digest; the image scan proves the result.
- **User:** fixed non-root `10001:10001` with no home and no shell. CI fails if any image reports
  a different `Config.User`.
- **Heap:** `-XX:MaxRAMPercentage=60` sizes the heap from the container limit. Metaspace is capped
  at 192 MiB (identity and catalog need about 129 MiB, ADR-0010 §8). The JVM exits on
  `OutOfMemoryError` so the orchestrator restarts it instead of leaving it half-alive.
- **Context:** `.dockerignore` excludes everything except `services/*/target/*-0.1.0-SNAPSHOT.jar`.
  Sources, `.env` and keys cannot reach an image by accident.

### 2. Compose `services` profile

The infrastructure stays the default Compose project, and the seven services join it under the
`services` profile (`docker compose --profile services up`). Shared YAML anchors give each service:

- a read-only root filesystem with a `tmpfs` `/tmp`;
- `cap_drop: [ALL]`;
- a memory limit (448 MiB for identity and catalog, 384 MiB for the rest);
- a readiness healthcheck. The JRE image has no `curl`, so the check is Bash `/dev/tcp`.

Only the gateway publishes a port (`127.0.0.1:8080`). The JWT signing key is a Compose `secret`
(a file mounted at `/run/secrets`), not an environment variable.

### 3. Workflow

`ci.yml` runs on pull requests, pushes to `main` and manual dispatch, with
`permissions: contents: read` and `persist-credentials: false`. Every third-party action is
pinned to a full commit SHA with the version in a comment.

| Job | When | What |
|---|---|---|
| `verify` | always | `./mvnw -Pcoverage verify`: unit and Testcontainers ITs, JaCoCo report; reports uploaded for 7 days |
| `scan` | always | Trivy filesystem scan for misconfigurations (Dockerfile, Helm, workflows) and committed secrets; fails on HIGH/CRITICAL |
| `images` | always | builds the seven images (never pushed), checks the non-root user, and scans every image with one pinned Trivy (each carries a different dependency set) |
| `helm` | always | chart sync check, `helm lint --strict` and render of every values profile (ADR-0012) |
| `kind` | push / manual | all seven services on an ephemeral kind cluster, smoke-tested (ADR-0012) |
| `e2e` | push / manual | Compose infrastructure plus the `services` profile, then the `-Pe2e` suite through the gateway, including the kill-and-restart scenarios |

Secrets in CI are ephemeral. `infra/ci/make-env.sh` writes `infra/docker/.env`, replacing every
`<replace-me>` with `openssl rand`, and generates a throwaway JWT key outside the repository. All
of it lives only for the job. No repository or organisation secrets are used.

### 4. No registry publishing

Images are built and scanned but never pushed. GHCR publishing (§15, optional) stays disabled until
someone checks its current pricing and limits and approves it. `values-prod.yaml` already names
`ghcr.io/<owner>` images, so enabling it later needs only a push step and `packages: write`.

## Consequences

- The pipeline uses only free GitHub-hosted runners for a public repository.
- A PR gets build, test, coverage, scans, images and chart checks in about 15 minutes. The heavier
  runtime proofs (kind, E2E) run on `main`, so a PR can merge before they run. A failure there
  shows on the commit and blocks nothing automatically; it is fixed forward.
- The coverage profile adds one JaCoCo agent per test JVM. The report is published but no
  threshold is enforced. A threshold would need an agreed baseline first.
- Dependency CVEs are gated on the built images, not the source tree. Every runtime jar of all
  seven services is in an image, and scanning `pom.xml` files would make Trivy resolve each BOM
  from Maven Central, which rate-limits (HTTP 429) and would make the gate flaky. Test-only
  dependencies are therefore not scanned.
- The Trivy gate can turn red without any code change when a new CVE is published for a pinned
  base image or dependency. That is intended: it is fixed by bumping the pin.
