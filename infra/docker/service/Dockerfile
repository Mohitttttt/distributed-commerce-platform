# syntax=docker/dockerfile:1
# One image definition for every Spring service (PROJECT_SPEC.md §13, ADR-0011).
#
#   ./mvnw -B -pl services/order-service -am package -DskipTests
#   docker build -f infra/docker/service/Dockerfile --build-arg SERVICE=order-service -t dcp/order-service:local .
#
# The build context is the repository root, but .dockerignore admits only the packaged service jars,
# so nothing else (sources, .env, keys) can reach an image. The jar is split into Spring Boot's
# layers (dependencies change rarely, the application often) for small rebuilds and pulls.
# Runtime: JRE only (no JDK, no build tools), a fixed non-root user, read-only friendly (writes only
# to /tmp), and a heap sized from the container's memory limit.
ARG JRE_IMAGE=eclipse-temurin:21.0.13.1_2-jre-noble@sha256:d8c4be3c3bfbb003cf84ce7ad32dd73533cee8f21bd8a0a1f9a38eaddcdfd443

FROM ${JRE_IMAGE} AS layers
ARG SERVICE
WORKDIR /build
COPY services/${SERVICE}/target/${SERVICE}-0.1.0-SNAPSHOT.jar app.jar
RUN java -Djarmode=tools -jar app.jar extract --layers --destination extracted

FROM ${JRE_IMAGE}
ARG SERVICE
LABEL org.opencontainers.image.title="dcp-${SERVICE}" \
      org.opencontainers.image.source="https://github.com/Mohitttttt/distributed-commerce-platform"
# OS security fixes published after the pinned base was built (e.g. glibc in Ubuntu 24.04): the
# base digest stays pinned for the JRE, and the CI Trivy gate fails on any fixable HIGH/CRITICAL.
RUN apt-get update \
 && DEBIAN_FRONTEND=noninteractive apt-get -y upgrade --no-install-recommends \
 && rm -rf /var/lib/apt/lists/* \
 && groupadd --system --gid 10001 dcp \
 && useradd --system --uid 10001 --gid dcp --no-create-home --home-dir /nonexistent --shell /usr/sbin/nologin dcp
WORKDIR /app
COPY --from=layers /build/extracted/dependencies/ ./
COPY --from=layers /build/extracted/spring-boot-loader/ ./
COPY --from=layers /build/extracted/snapshot-dependencies/ ./
COPY --from=layers /build/extracted/application/ ./
USER 10001:10001
# Heap from the container limit; metaspace bounded (identity/catalog need ~129 MB, ADR-0010 §8).
# Overridable per deployment through JAVA_TOOL_OPTIONS.
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=60 -XX:MaxMetaspaceSize=192m -XX:+UseSerialGC -XX:+ExitOnOutOfMemoryError -Djava.security.egd=file:/dev/urandom"
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
