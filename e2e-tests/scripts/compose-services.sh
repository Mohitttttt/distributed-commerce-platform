#!/usr/bin/env bash
# Service control for the E2E failure scenarios when the services run in the Compose `services`
# profile (CI, Phase 9). Same contract as host-services.sh: returns once the action is complete.
#
#   e2e-tests/scripts/compose-services.sh kill|stop|start <service>
set -euo pipefail
root="$(cd "$(dirname "$0")/../.." && pwd)"
compose=(docker compose -f "$root/infra/docker/docker-compose.yml" --profile services)
action="${1:?action}"; svc="${2:?service}"
case "$action" in
    kill) "${compose[@]}" kill -s KILL "$svc" ;;
    stop) "${compose[@]}" stop "$svc" ;;
    start)
        "${compose[@]}" start "$svc"
        for _ in $(seq 1 90); do
            id="$("${compose[@]}" ps -q "$svc")"
            [ "$(docker inspect -f '{{.State.Health.Status}}' "$id" 2>/dev/null)" = healthy ] && { echo "$svc healthy"; exit 0; }
            sleep 2
        done
        echo "$svc not healthy after 180 s" >&2; exit 1 ;;
    *) echo "usage: $0 kill|stop|start <service>" >&2; exit 2 ;;
esac
