#!/usr/bin/env bash
# The umbrella chart can only read files inside itself, so it carries copies of the broker topology,
# the broker access-control matrix, rabbitmq.conf and the PostgreSQL init script. This keeps them
# identical to the Compose originals (the single source of truth).
#
#   infra/helm/sync-files.sh          copy the originals into the chart
#   infra/helm/sync-files.sh --check  fail if a copy differs (CI)
set -euo pipefail
root="$(cd "$(dirname "$0")/../.." && pwd)"
pairs="infra/docker/rabbitmq/topology.json:infra/helm/dcp/files/topology.json
infra/docker/rabbitmq/access-control.json:infra/helm/dcp/files/access-control.json
infra/docker/rabbitmq/rabbitmq.conf:infra/helm/dcp/files/rabbitmq.conf
infra/docker/postgres/init/01-create-service-databases.sh:infra/helm/dcp/files/postgres-init.sh"
status=0
while IFS=: read -r src dst; do
    if [ "${1:-}" = --check ]; then
        cmp -s "$root/$src" "$root/$dst" || { echo "out of sync: $dst (run infra/helm/sync-files.sh)" >&2; status=1; }
    else
        cp "$root/$src" "$root/$dst"
    fi
done <<< "$pairs"
exit $status
