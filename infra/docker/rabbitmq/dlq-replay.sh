#!/usr/bin/env bash
# Replays parked messages of one queue's DLQ to their original route (docs/runbooks/dlq-replay.md).
#
#   infra/docker/rabbitmq/dlq-replay.sh <main queue> [--max N] [--dry-run]
#   e.g.  infra/docker/rabbitmq/dlq-replay.sh inventory.commands.q --dry-run
#
# Runs com.dcp.messaging.dlq.DlqReplay as the broker administrator of the local Compose stack.
# Credentials are read literally from infra/docker/.env (never sourced) and passed to the JVM in its
# environment only, never on a command line. Override the target with RABBITMQ_HOST / RABBITMQ_PORT.
# Exit status: 0 all replayed (or listed), 1 some kept in the DLQ, 2 usage or connection error.
set -euo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
env_file="$root/infra/docker/.env"
module="$root/platform/common-messaging"
[ -f "$env_file" ] || { echo "dlq-replay: $env_file not found" >&2; exit 2; }

env_value() {
    local line
    line="$(grep -E "^$1=" "$env_file" | tail -n 1 || true)"
    line="${line#*=}"; printf '%s' "${line%$'\r'}"
}

# Classes and the module's runtime classpath (Maven offline; builds the module once if needed).
cp_file="$module/target/dlq-replay.classpath"
if [ ! -f "$module/target/classes/com/dcp/messaging/dlq/DlqReplay.class" ] || [ ! -f "$cp_file" ]; then
    (cd "$root" && ./mvnw -q -B -o -pl platform/common-messaging compile dependency:build-classpath \
        -Dmdep.outputFile="$cp_file" -Dmdep.includeScope=runtime) >&2
fi
sep=":"; case "$(uname -s)" in MINGW*|MSYS*|CYGWIN*) sep=";" ;; esac
classpath="$module/target/classes$sep$(cat "$cp_file")"

RABBITMQ_ADMIN_USER="$(env_value RABBITMQ_ADMIN_USER)" \
RABBITMQ_ADMIN_PASSWORD="$(env_value RABBITMQ_ADMIN_PASSWORD)" \
RABBITMQ_HOST="${RABBITMQ_HOST:-localhost}" RABBITMQ_PORT="${RABBITMQ_PORT:-5672}" \
    exec "${JAVA_HOME:+$JAVA_HOME/bin/}java" -Xmx64m -cp "$classpath" com.dcp.messaging.dlq.DlqReplay "$@"
