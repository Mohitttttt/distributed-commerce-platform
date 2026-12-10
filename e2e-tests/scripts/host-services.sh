#!/usr/bin/env bash
# Runs the packaged services as host JVMs against the Compose infrastructure, for the E2E suite
# (README "End-to-end tests") and its failure scenarios (ServiceControl).
#
#   e2e-tests/scripts/host-services.sh start-all | stop-all
#   e2e-tests/scripts/host-services.sh start|stop|kill <service>     e.g. kill order-service
#
# start waits until the service's readiness probe is UP; kill is a hard kill (no graceful shutdown),
# stop a graceful one. Build the jars first: ./mvnw -pl services/<module> -am package -DskipTests
#
# Configuration comes from infra/docker/.env, read literally (never sourced). A variable already set
# in the environment wins, so a run can override, e.g., JWT_SIGNING_KEY_PATH. Host ports follow the
# Compose overrides DCP_POSTGRES_HOST_PORT / DCP_VALKEY_HOST_PORT (defaults 5432 / 6379).
# E2E timings (unless set): Payment latency 3 s, Order step timeout 5 s, pre-commit deadline 30 s,
# reconciliation backoff from 10 s.
set -euo pipefail

root="$(cd "$(dirname "$0")/../.." && pwd)"
run_dir="$root/e2e-tests/target/host-services"
mkdir -p "$run_dir"
env_file="$root/infra/docker/.env"
[ -f "$env_file" ] || { echo "host-services: $env_file not found (copy .env.example)" >&2; exit 1; }

while IFS= read -r line || [ -n "$line" ]; do
    line="${line%$'\r'}"
    case "$line" in ''|\#*) continue ;; esac
    key="${line%%=*}"
    case "$key" in *[!A-Za-z0-9_]*|'') continue ;; esac
    [ -n "${!key+x}" ] || export "$key=${line#*=}"
done < "$env_file"

pg_port="${DCP_POSTGRES_HOST_PORT:-5432}"
export VALKEY_HOST=localhost VALKEY_PORT="${DCP_VALKEY_HOST_PORT:-6379}" RABBITMQ_HOST=localhost
export IDENTITY_JWKS_URI=http://localhost:8081/.well-known/jwks.json
export IDENTITY_TOKEN_URI=http://localhost:8081/oauth2/token
export IDENTITY_SERVICE_URL=http://localhost:8081 CATALOG_SERVICE_URL=http://localhost:8082
export INVENTORY_SERVICE_URL=http://localhost:8083 ORDER_SERVICE_URL=http://localhost:8084
export PAYMENT_SERVICE_URL=http://localhost:8085 NOTIFICATION_SERVICE_URL=http://localhost:8086
export DCP_PAYMENT_SIMULATION_LATENCY="${DCP_PAYMENT_SIMULATION_LATENCY:-3s}"
export DCP_SAGA_STEPTIMEOUT="${DCP_SAGA_STEPTIMEOUT:-5s}"
export DCP_SAGA_PRECOMMITDEADLINE="${DCP_SAGA_PRECOMMITDEADLINE:-30s}"
# Reconciliation retries a case after 10 s (doubling) instead of 1 min, so recovery fits a test run.
export DCP_RECONCILIATION_BACKOFF_INITIAL="${DCP_RECONCILIATION_BACKOFF_INITIAL:-10s}"
# Six JVMs on an 8 GB host (CLAUDE.md, ADR-0010 §8): identity and catalog need ~129 MB metaspace.
export JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS:--Xmx256m -XX:MaxMetaspaceSize=192m -XX:+UseSerialGC}"
java="${JAVA_HOME:+$JAVA_HOME/bin/}java"

port_of() {
    case "$1" in
        api-gateway) echo 8080 ;; identity-service) echo 8081 ;; catalog-service) echo 8082 ;;
        inventory-service) echo 8083 ;; order-service) echo 8084 ;; payment-service) echo 8085 ;;
        notification-service) echo 8086 ;;
        *) echo "host-services: unknown service $1" >&2; exit 2 ;;
    esac
}

ready() { curl -sf "http://localhost:$(port_of "$1")/actuator/health/readiness" >/dev/null 2>&1; }

pid_of() { [ -f "$run_dir/$1.pid" ] && cat "$run_dir/$1.pid" || true; }

alive() { local pid; pid="$(pid_of "$1")"; [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; }

start() {
    local svc="$1" jar db
    if alive "$svc"; then echo "$svc already running"; return 0; fi
    jar="$root/services/$svc/target/$svc-0.1.0-SNAPSHOT.jar"
    [ -f "$jar" ] || { echo "host-services: $jar missing; package it first" >&2; exit 1; }
    if [ "$svc" != api-gateway ]; then
        db="${svc%-service}"
        export "$(echo "$db" | tr a-z A-Z)_DB_URL=jdbc:postgresql://localhost:$pg_port/${db}_db"
    fi
    nohup "$java" -jar "$jar" >>"$run_dir/$svc.log" 2>&1 &
    echo $! >"$run_dir/$svc.pid"
    for _ in $(seq 1 90); do
        if ready "$svc"; then echo "$svc ready"; return 0; fi
        alive "$svc" || { echo "$svc exited; see $run_dir/$svc.log" >&2; tail -20 "$run_dir/$svc.log" >&2; exit 1; }
        sleep 2
    done
    echo "$svc not ready after 180 s; see $run_dir/$svc.log" >&2
    exit 1
}

stop() {
    local svc="$1" signal="$2" pid
    pid="$(pid_of "$svc")"
    if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then
        kill "$signal" "$pid" 2>/dev/null || true
        for _ in $(seq 1 60); do kill -0 "$pid" 2>/dev/null || break; sleep 1; done
    fi
    rm -f "$run_dir/$svc.pid"
    # The port must be free before a restart; readiness must be down so callers see the outage.
    for _ in $(seq 1 30); do ready "$svc" || break; sleep 1; done
    echo "$svc stopped ($signal)"
}

# Start order: Identity first (JWKS, tokens), then the participants, Order, and the gateway last.
all="identity-service catalog-service inventory-service payment-service order-service api-gateway"

case "${1:-}" in
    start-all) for s in $all; do start "$s"; done ;;
    stop-all) for s in $(echo "$all" | tr ' ' '\n' | tac); do stop "$s" -TERM; done ;;
    start) start "${2:?service}" ;;
    stop) stop "${2:?service}" -TERM ;;
    kill) stop "${2:?service}" -KILL ;;
    *) echo "usage: $0 start-all|stop-all|start <service>|stop <service>|kill <service>" >&2; exit 2 ;;
esac
