# ADR-0001: Technology Versions and Dependency Management

| | |
|---|---|
| **Status** | Accepted (Phase 0.2) |
| **Date** | 2026-12-05 |
| **Deciders** | Project author (human approval), implementing agent |
| **Related** | `PROJECT_SPEC.md` §1.3, §2, §13, §16; `AGENTS.md` §4, §6 |

## Context

`PROJECT_SPEC.md` §2 requires Java 21 LTS, the latest stable Spring Boot line, the Spring Cloud release train compatible with it, Maven (wrapper) multi-module builds, and Testcontainers, with exact versions "pinned once in `platform/platform-bom` during Phase 0 and recorded in ADR-0001". `AGENTS.md` §4 forbids version literals in service POMs. The Paid Resource Policy (§1.3) requires free, open-source, local tooling. The development machine has 8 GB RAM (§13).

Versions were verified on 2026-12-05 against official sources (listed under *Evidence*), not assumed. A version is not "newest therefore chosen": each choice below states why it was preferred over the alternatives.

## Decision

### Pinned versions

| Component | Version | Where it is pinned | Notes |
|---|---|---|---|
| JDK | **Eclipse Temurin 21.0.13.1+2** (Java 21 LTS) | Developer machine; CI `setup-java` (Phase 9); `java.version=21` in `platform-bom` | Free, open source. Oracle JDK 21 is **not** used (see *Alternatives*). |
| Spring Boot | **4.2.0** | `platform/platform-bom/pom.xml` → parent `spring-boot-starter-parent:4.2.0` | Brings Spring Framework 7.1.x and all Boot-managed libraries. |
| Spring Cloud | **2026.0.0** (Paddington) | `platform/platform-bom/pom.xml` → `spring-cloud.version`, imported `spring-cloud-dependencies` BOM | Officially linked to Boot 4.2.x. |
| Maven | **3.10.2** | `.mvn/wrapper/maven-wrapper.properties` (Maven Wrapper, with distribution SHA-256) | Builds always run through `mvnw`/`mvnw.cmd`. |
| Testcontainers | **2.0.5** | Not pinned by us — **managed by Spring Boot 4.2.0** | Must not be overridden. |

### Libraries managed by Spring Boot 4.2.0 (not pinned by us)

Taken from the official Boot 4.2.0 managed-dependency table; the resolved values are re-checked locally (see *Local verification*).

| Library | Managed version |
|---|---|
| Spring Framework | 7.1.x (Boot requires ≥ 7.1.0) |
| Spring AMQP / `spring-rabbit` | 4.2.0 |
| Flyway (`flyway-core`, `flyway-database-postgresql`) | 12.11.0 |
| PostgreSQL JDBC driver (`org.postgresql:postgresql`) | 42.7.14 |
| JUnit Jupiter | 6.1.3 |
| Testcontainers (`org.testcontainers:*`) | 2.0.5 |
| `spring-boot-testcontainers` | 4.2.0 |

### Testcontainers 2.x conventions

Since 2.0 every module except the core artifact carries the `testcontainers-` prefix, and container classes moved out of `org.testcontainers.containers`. The 1.x coordinates (e.g. `org.testcontainers:postgresql`) stop at 1.21.x and must never be used — they would silently pull an old version.

| Purpose | Artifact (`org.testcontainers`) | Class |
|---|---|---|
| Core | `testcontainers` | — |
| JUnit 5 | `testcontainers-junit-jupiter` | `@Testcontainers`, `@Container` |
| PostgreSQL | `testcontainers-postgresql` | `org.testcontainers.postgresql.PostgreSQLContainer` (non-generic) |
| RabbitMQ | `testcontainers-rabbitmq` | `org.testcontainers.rabbitmq.RabbitMQContainer` |
| Valkey (Redis-compatible) | *(no dedicated module)* | `GenericContainer` on the Valkey image + `@ServiceConnection(name = "redis")` (connection details are protocol-level; see "Cache store" below) |
| Spring integration | `org.springframework.boot:spring-boot-testcontainers` | `@ServiceConnection` |

### Dependency-management policy

1. **Single source of truth.** All third-party versions live in `platform/platform-bom/pom.xml`: the Spring Boot version (its parent), the Spring Cloud release-train version, and any future library not managed by Boot or Cloud. Internal module versions are managed there too.
2. **Inheritance chain.** `spring-boot-starter-parent:4.2.0` → `platform-bom` (versions only) → root `pom.xml` (aggregator + shared build configuration) → modules. Using the Boot starter parent means plugin versions are the ones Spring Boot 4.2.0 tested, rather than versions chosen by us. The BOM is referenced by `relativePath`, so a clean checkout builds without installing anything first.
3. **No version literals** in module POMs (`AGENTS.md` §4). A module declares `groupId:artifactId` only.
4. **Prefer Boot/Cloud-managed versions.** A library is added to `platform-bom` with an explicit version only when neither BOM manages it. Overriding a Boot-managed version (e.g. Testcontainers) needs a new ADR or an amendment with the reason and evidence.
5. **Every new pinned version** records its official source in this ADR (or a successor) in the same change.
6. **Upgrades** are separate changes: one line at a time, full `./mvnw verify`, ADR updated. Patch upgrades within the selected lines (Boot 4.2.x, Cloud 2026.0.x, Temurin 21.0.x) are expected and do not need a new ADR, only an amendment entry.
7. **Build guards.** The root POM runs `maven-enforcer-plugin` (version managed by Boot) requiring Java 21 and Maven ≥ 3.10.2.
8. **Licences.** Only free, OSS, licence-compatible dependencies (Paid Resource Policy; `AGENTS.md` §11).

### Compatibility evidence

| Pairing | Evidence |
|---|---|
| Java 21 ↔ Boot 4.2.0 | Boot 4.2.0 system requirements: "requires at least Java 17 and is compatible with versions up to and including Java 27." |
| Spring Framework ↔ Boot 4.2.0 | Same page: "Spring Framework 7.1.0 or above is also required." (Boot manages it.) |
| Maven 3.10.2 ↔ Boot 4.2.0 | Boot system requirements and Maven plugin docs: Maven "3.6.3 or later". Maven 3.10.x runs on JDK 8+. |
| Spring Cloud 2026.0.x ↔ Boot 4.2.x | Spring's official generations API (`api.spring.io/projects/spring-cloud/generations`): 2026.0.x `linkedGenerations.spring-boot = ["4.2.x"]`. GA announcement (2026-11-20): "This release is based on Spring Boot 4.2.0"; ships Spring Cloud Commons 5.1.0 and Gateway 5.1.0. |
| Testcontainers 2.0.5 ↔ Boot 4.2.0 | Boot 4.2.0 managed-dependency coordinates list `org.testcontainers` artifacts at 2.0.5 and `spring-boot-testcontainers` 4.2.0; Testcontainers module pages show `testcontainers-postgresql` / `testcontainers-rabbitmq` at 2.0.5. |
| Temurin 21.0.13.1+2 | Adoptium support page: latest Java 21 release `jdk-21.0.13.1+2` (Nov 2026), next due Jan 2027 (21.0.14), end of availability "At least Sep 2031". |

**Caveat:** the human-readable compatibility table on `spring.io/projects/spring-cloud` and the `spring-cloud-release` "Supported Versions" wiki had **not yet** been updated with a 2026.0.x row on 2026-12-05 (latest row: 2025.1.x ↔ Boot 4.0.x/4.1.x). The pairing above therefore rests on the official generations API and the GA announcement. Re-check the table when it is updated.

### Local verification (Phase 0.2)

Recorded from the build on this machine; see the Phase 0.2 report. Resolved through `mvnw` (Maven 3.10.2, Temurin 21.0.13.1+2):

Toolchain:

| Item | Resolved |
|---|---|
| `mvnw.cmd --version` | Apache Maven 3.10.2 (61b8bc355f4c4325463c22aa9afe4e7811a290f8), Java 21.0.13.1, Eclipse Adoptium |
| Maven Wrapper | `maven-wrapper-plugin` 3.3.4, `distributionType=only-script` (no wrapper JAR committed), `distributionSha256Sum=7d69999d218e025cf1c14691ba748a09706e47999bd505009403cef9d757c2df` (computed from the Maven 3.10.2 ZIP after verifying Apache's published SHA-512 and GPG signature). A wrong checksum was shown to abort the wrapper. |
| `maven.compiler.release` | 21 |

Dependency management, read from the effective POM of `dcp-parent` (`mvnw help:effective-pom`):

| Artifact | Resolved |
|---|---|
| `org.springframework.boot:spring-boot` | 4.2.0 |
| `org.springframework:spring-core` | 7.1.0 |
| `org.springframework.cloud:spring-cloud-commons` | 5.1.0 |
| `org.springframework.cloud:spring-cloud-starter-gateway-server-webflux` / `spring-cloud-gateway-server-webflux` | 5.1.0 |
| `org.springframework.cloud:spring-cloud-starter-circuitbreaker-resilience4j` | 5.1.0 |
| `io.github.resilience4j:resilience4j-core` | 2.4.0 (managed via Spring Cloud 2026.0.0) |
| `org.springframework.amqp:spring-rabbit` | 4.2.0 |
| `org.flywaydb:flyway-core`, `flyway-database-postgresql` | 12.11.0 |
| `org.postgresql:postgresql` | 42.7.14 |
| `org.junit.jupiter:junit-jupiter` | 6.1.3 |
| `org.testcontainers:testcontainers`, `-junit-jupiter`, `-postgresql`, `-rabbitmq` | 2.0.5 |
| `org.springframework.boot:spring-boot-testcontainers` | 4.2.0 |

Build plugins (versions inherited from `spring-boot-starter-parent:4.2.0`, observed in the build log): `maven-enforcer-plugin` 3.6.3, `maven-compiler-plugin` 3.16.0, `maven-surefire-plugin` 3.6.1.

These local results match the official evidence above; no version was overridden.

## Alternatives considered

| Alternative | Why not chosen |
|---|---|
| Spring Boot **4.1.3** + Spring Cloud **2025.1.5** (Oakwood) | Mature and officially paired, but OSS support ends 2027-07-31 (Cloud 2025.1.x generations entry), likely before the project's later phases. **Kept as the documented fallback** if a required library is not yet compatible with Boot 4.2. |
| Spring Boot 4.0.x | OSS support ends 2026-12-31. |
| Spring Boot 3.5.x + Spring Cloud 2025.0.x | Previous major generation; would require a later major migration. |
| Java 25 LTS | Longer support (Temurin: at least Sep 2033) and supported by Boot 4.2, but `PROJECT_SPEC.md` mandates Java 21. Changing it requires a spec update; revisit at a later phase. |
| Oracle JDK 21 | Oracle's JDK 21 updates from October 2026 onward are offered under the Java SE OTN licence — conflicts with the Paid Resource Policy. |
| Maven 3.9.16 | Still maintained, but the Maven project calls 3.10.2 "the recommended version for all users". Acceptable fallback. |
| Maven 4.0.0-rc-7 | Not GA; Maven states it is "NOT safe for production use". |
| Gradle | Excluded by `AGENTS.md` §4 (Maven only). |
| Importing `spring-boot-dependencies` instead of inheriting `spring-boot-starter-parent` | Would require us to choose and pin every Maven plugin version ourselves. Inheriting the starter parent reuses Boot-tested plugin versions. |
| Overriding Testcontainers to a newer 2.x | No need; Boot-managed 2.0.5 is consistent with the rest of Boot's test stack. |

## Resource constraints (8 GB RAM)

- Maven runs with a capped heap via `.mvn/jvm.config` so builds coexist with Docker/WSL and an IDE.
- Testcontainers suites (from Phase 2 onward) will use the singleton-container pattern and the same image major versions as Compose (`AGENTS.md` §7) to bound memory.
- Docker Desktop/WSL memory capping (`.wslconfig`, `PROJECT_SPEC.md` §13) is deferred to Phase 0.3 by explicit human instruction.
- The JDK is a portable ZIP install under `C:\Users\mohit\dev-tools` (no administrator rights available for the MSI). It has no auto-updater; patch updates are applied manually.

## Deferred decisions and versions requiring verification

These are **unresolved** and must not be added to a POM until verified against official sources and recorded here:

| Item | Status | Needed by |
|---|---|---|
| springdoc-openapi exact version | **Resolved (Phase 1, 2026-12-06): 3.2.1**, pinned in `platform-bom`. Evidence: Maven Central `maven-metadata.xml` lists 3.2.1 as the latest release (updated 2026-11-20), and the `springdoc-openapi` 3.2.1 parent POM declares `spring-boot-starter-parent` **4.2.0**, our exact Boot version. | Phase 1 |
| Container image tags | **Store chosen (Valkey, see "Cache store")**; tags proposed in Phase 0.3: `postgres:18.7-alpine3.24`, `rabbitmq:4.4.1-management-alpine`, `valkey/valkey:9.2.1-alpine3.24`. Pinned in `infra/docker/docker-compose.yml` by tag **and** multi-platform OCI index digest, read from registry manifests (`docker buildx imagetools inspect`, no image pulled) on 2026-12-05: postgres `sha256:0115267ab5a509022df9319c77be365cef335adb71556c75f60f5360ee247e71`, rabbitmq `sha256:74a59d9520d8b80f11871ba942e8a63645050b6500b5b74c22475c91ac4ad089`, valkey `sha256:89a978dab433c98ba6dfcd06cb94a8adb57ccc465306d35e4e03bd3ce5083b66`. Not final until the Compose stack is verified healthy. | Phase 0.3 |
| Valkey with Spring Data Redis / Lettuce | **Proven in Phase 1** by the identity-service and api-gateway integration tests (Lettuce, Lua scripts, sorted sets) against `valkey/valkey:9.2.1-alpine3.24`. | Phase 1 |
| Formatting / static-analysis tooling (e.g. Spotless, Checkstyle) and versions | Unresolved. Phase 0 exit includes "formatting/static checks". | Phase 0 (later step) |
| Dependency vulnerability scanner (OWASP Dependency-Check or Trivy) | Unresolved. | Phase 9 (CI) |
| JaCoCo coverage gate configuration | Plugin version comes from Boot if managed; to be confirmed when configured. | Phase 1+ |
| Resilience4j | **Resolved locally:** managed by Spring Cloud 2026.0.0 (`resilience4j-core` 2.4.0, `spring-cloud-starter-circuitbreaker-resilience4j` 5.1.0). Do not pin separately. | Phase 2/4 |
| jqwik (property-based testing) version | Unresolved (not managed by Boot or Cloud). | Phase 4/5 |
| Spring Cloud Gateway starter | **Resolved (Phase 1): WebFlux variant** (`spring-cloud-starter-gateway-server-webflux` 5.1.0, managed). See ADR-0004. | Phase 1 |
| OpenTelemetry approach (Q2) and versions | **Resolved (Phase 7): Micrometer Tracing on the OpenTelemetry bridge** via `spring-boot-starter-opentelemetry` (Boot-managed: Micrometer Tracing 1.8.0, OpenTelemetry 1.68.0), no Java agent. See ADR-0010. | Phase 7 |
| Mapping library (Q4) | **Resolved (Phase 1): hand-written mappers**, no mapping library. See ADR-0004. | Phase 1 |
| Spring Cloud compatibility table row for 2026.0.x | Re-check when spring.io updates the table. | Next ADR review |

## Cache store: Valkey instead of Redis (decided 2026-12-05, Phase 0.3)

**Decision (human, current session):** use **Valkey** as the Redis-compatible store for caching and rate limiting. Applications keep using Spring Data Redis / Lettuce and the Redis protocol; only the server changes.

**Licensing rationale:**
- Redis 7.4.x is licensed RSALv2 or SSPLv1 only. Neither is OSI-approved.
- Redis 8.0+ adds AGPLv3 as an option. That is OSI-approved, but it brings copyleft obligations into a portfolio project for no benefit.
- Valkey is described by its project as "an open source (BSD) high-performance key/value datastore", and its footer says it includes "3-Clause BSD-licensed Redis code". It is a permissive licence with no copyleft and no usage restrictions, which fits `AGENTS.md` §11 (no incompatible licences) and the Paid Resource Policy (free, open-source, local).

**Version:** Valkey 9.2.1 is listed on valkey.io as the latest release, dated 26 November 2026. GitHub release notes say 25 November; this does not affect the choice. The image is `valkey/valkey:9.2.1-alpine3.24`, from the project's own Docker Hub namespace. `library/valkey` returned 404, so this is not a Docker Official Image.

**Spec impact:**
- PROJECT_SPEC.md says "Redis 7+" (§2) and refers to Redis throughout as the cache and rate-limit store. Valkey is wire-compatible, so the architecture is unchanged.
- A wording update to the spec has been **proposed to the human, not applied**. Until it is applied, read "Redis" in the governing documents as "the Redis-protocol store (Valkey)".

**Risks:**
- Spring Data Redis docs do not name Valkey as supported. Compatibility rests on the shared protocol and must be proven by an integration test (see Deferred decisions).
- The image is not a Docker Official Image, so the tag and digest must be re-verified on every upgrade.

Sources: https://valkey.io/ , https://github.com/valkey-io/valkey/releases , https://redis.io/legal/licenses/ , https://hub.docker.com/v2/repositories/valkey/valkey/tags

## Consequences

- One file (`platform-bom`) changes for any version upgrade; module POMs stay version-free.
- The build fails fast on a wrong JDK or an old Maven.
- Boot 4.2.0 and Cloud 2026.0.0 are recent GA releases (late November 2026); third-party libraries may lag. The fallback pair is documented above.
- Testcontainers 2.x coordinate renames must be followed in every module.

## Evidence (official sources, accessed 2026-12-05)

- Spring Boot project page (current 4.2.0): https://spring.io/projects/spring-boot
- Spring Boot 4.2.0 announcement: https://spring.io/blog/2026/11/19/spring-boot-4-2-0-available-now/
- Spring Boot system requirements: https://docs.spring.io/spring-boot/system-requirements.html
- Spring Boot managed dependency coordinates: https://docs.spring.io/spring-boot/appendix/dependency-versions/coordinates.html
- Spring Boot Testcontainers reference: https://docs.spring.io/spring-boot/reference/testing/testcontainers.html
- Spring Cloud 2026.0.0 GA announcement: https://spring.io/blog/2026/11/20/spring-cloud-2026-0-0-has-been-released/
- Spring Cloud generations (support dates, Boot linkage): https://api.spring.io/projects/spring-cloud/generations
- Spring Cloud project page / compatibility table: https://spring.io/projects/spring-cloud
- Spring Cloud supported versions wiki: https://github.com/spring-cloud/spring-cloud-release/wiki/Supported-Versions
- Testcontainers PostgreSQL module: https://java.testcontainers.org/modules/databases/postgres/
- Testcontainers RabbitMQ module: https://java.testcontainers.org/modules/rabbitmq/
- Testcontainers JUnit 5 quickstart: https://java.testcontainers.org/quickstart/junit_5_quickstart/
- Testcontainers 2.0.5 sources (package names): https://github.com/testcontainers/testcontainers-java/tree/2.0.5
- Apache Maven download page: https://maven.apache.org/download.cgi
- Apache Maven release history: https://maven.apache.org/docs/history.html
- Adoptium Temurin support: https://adoptium.net/support
- Adoptium API (21.0.13.1+2 assets and checksums): https://api.adoptium.net/v3/assets/latest/21/hotspot?os=windows&architecture=x64&image_type=jdk
- Oracle Java SE support roadmap (licensing): https://www.oracle.com/java/technologies/java-se-support-roadmap.html
- springdoc-openapi compatibility: https://github.com/springdoc/springdoc-openapi
