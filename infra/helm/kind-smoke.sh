#!/usr/bin/env bash
# Phase 10 smoke test on an ephemeral kind cluster (ADR-0012).
#
#   infra/helm/kind-smoke.sh [values-file] [--keep]
#
# Default values file: infra/helm/dcp/values-local.yaml (data stores + identity, catalog, gateway,
# sized for a ~2.5 GB Docker VM). CI passes infra/helm/dcp/values-ci.yaml for all seven services.
# Steps: create the cluster (its kubeconfig in a temporary file, never ~/.kube/config), build and
# load the images of the enabled services (jars from ./mvnw package), generate a throwaway signing
# key, install the chart with --wait, then through the gateway: register, log in as the bootstrap
# administrator, call an authenticated endpoint, check Identity's outbox drains through the broker,
# and (when catalog is enabled) create and read a product. Finally it checks that NetworkPolicies are enforced
# (a pod without a policy cannot reach PostgreSQL). The cluster is deleted unless --keep.
#
# Tools: kind, helm and kubectl on PATH, or KIND / HELM / KUBECTL set to their paths.
set -euo pipefail
root="$(cd "$(dirname "$0")/../.." && pwd)"
values="$root/infra/helm/dcp/values-local.yaml"; keep=false
for arg in "$@"; do case "$arg" in --keep) keep=true ;; *) values="$arg" ;; esac; done
KIND="${KIND:-kind}"; HELM="${HELM:-helm}"; KUBECTL="${KUBECTL:-kubectl}"
cluster=dcp-smoke; ns=dcp
work="$(mktemp -d)"
export KUBECONFIG="$work/kubeconfig"
k() { "$KUBECTL" -n "$ns" "$@"; }
# A small node can stall the API server briefly right after the install: retry transient failures.
retry() { local i; for i in 1 2 3 4 5 6; do "$@" && return 0; echo "smoke: retrying: $*" >&2; sleep 10; done; "$@"; }
cleanup() {
    [ -n "${pf_pid:-}" ] && kill "$pf_pid" 2>/dev/null || true
    if [ "$keep" = false ]; then "$KIND" delete cluster --name "$cluster" >/dev/null 2>&1 || true; fi
    rm -rf "$work"
}
trap cleanup EXIT

"$HELM" dependency build "$root/infra/helm/dcp" >/dev/null
services=$("$HELM" template dcp "$root/infra/helm/dcp" -f "$values" | sed -n 's#^ *image: dcp/\([a-z-]*\):.*#\1#p' | sort -u)
echo "smoke: services $(echo $services | tr '\n' ' ')"

echo "smoke: creating kind cluster $cluster"
"$KIND" create cluster --name "$cluster" --kubeconfig "$KUBECONFIG" --wait 120s
# Cap the node container: on a shared Docker VM an out-of-memory smoke then kills only its own pods,
# never other containers on the VM.
if [ -n "${KIND_NODE_MEMORY:-}" ]; then
    docker update --memory "$KIND_NODE_MEMORY" --memory-swap "$KIND_NODE_MEMORY" "$cluster-control-plane" >/dev/null
    echo "smoke: node memory capped at $KIND_NODE_MEMORY"
fi

for svc in $services; do
    docker build -q -f "$root/infra/docker/service/Dockerfile" --build-arg SERVICE="$svc" -t "dcp/$svc:local" "$root" >/dev/null
    "$KIND" load docker-image --name "$cluster" "dcp/$svc:local" >/dev/null
    echo "smoke: image dcp/$svc:local loaded"
done

"$KUBECTL" create namespace "$ns" >/dev/null
"$root/infra/scripts/generate-jwt-keys.sh" "$work/keys" smoke-key >/dev/null
k create secret generic dcp-jwt-signing-key --from-file=private.pem="$work/keys/smoke-key-private.pem" >/dev/null

echo "smoke: installing the chart (waits for readiness)"
start=$(date +%s)
"$HELM" upgrade --install dcp "$root/infra/helm/dcp" -n "$ns" -f "$values" \
    --set global.jwtKeyId=smoke-key --wait --timeout 20m
echo "smoke: ready after $(( $(date +%s) - start )) s"
k get pods -o wide
revision="$(retry "$HELM" -n "$ns" history dcp --max 1 -o json | sed -n 's/.*"revision":\([0-9]*\).*/\1/p')"
retry k wait --for=condition=complete "job/rabbitmq-provisioning-r$revision" --timeout 5m

k port-forward svc/api-gateway 18080:8080 >/dev/null 2>&1 & pf_pid=$!
for _ in $(seq 1 30); do curl -s -o /dev/null http://localhost:18080/actuator/health 2>/dev/null && break; sleep 1; done
api=http://localhost:18080/api/v1

uuid4() { od -An -N16 -tx1 /dev/urandom | tr -d ' \n' | sed -E 's/^(.{8})(.{4}).(.{3}).(.{3})(.{12})$/\1-\2-4\3-a\4-\5/'; }
status() { curl -s -o "$work/body" -w '%{http_code}' "$@"; }
admin_password="$(retry k get secret dcp-secrets -o jsonpath='{.data.IDENTITY_BOOTSTRAP_ADMIN_PASSWORD}' | base64 -d)"
email="smoke-$(date +%s)@dcp.local"
[ "$(status -X POST -H 'Content-Type: application/json' -d "{\"email\":\"$email\",\"password\":\"Kx7-$(od -An -N8 -tx1 /dev/urandom | tr -d ' \n')\"}" $api/auth/register)" = 202 ] \
    || { echo "smoke: register failed: $(cat "$work/body")" >&2; exit 1; }
echo "smoke: registered a customer (202)"
printf '{"email":"admin@dcp.local","password":"%s"}' "$admin_password" > "$work/login.json"
[ "$(status -X POST -H 'Content-Type: application/json' --data-binary @"$work/login.json" $api/auth/login)" = 200 ] \
    || { echo "smoke: admin login failed" >&2; exit 1; }
token="$(sed -n 's/.*"accessToken":"\([^"]*\)".*/\1/p' "$work/body")"
echo "smoke: administrator logged in (200)"
[ "$(status -H "Authorization: Bearer $token" $api/users/me)" = 200 ] || { echo "smoke: /users/me failed" >&2; exit 1; }
[ "$(status $api/users/me)" = 401 ] || { echo "smoke: /users/me without a token was not 401" >&2; exit 1; }
echo "smoke: gateway validates JWTs (200 with a token, 401 without)"

# Identity's outbox publishes UserRegistered with identity-service's own broker user: it drains only
# if the provisioning Job created the user, its permissions and the topology.
pending=1
for _ in $(seq 1 30); do
    pending="$(k exec statefulset/postgres -- psql -qtA -U postgres -d identity_db \
        -c 'SELECT count(*) FROM outbox_message WHERE published_at IS NULL' | tr -d '\r')"
    [ "$pending" = 0 ] && break; sleep 2
done
[ "$pending" = 0 ] || { echo "smoke: identity outbox not drained ($pending pending)" >&2; exit 1; }
echo "smoke: identity outbox drained through the provisioned broker"

if echo "$services" | grep -qx catalog-service; then
    sku="SMOKE-$(date +%s)"
    [ "$(status -X POST -H "Authorization: Bearer $token" -H 'Content-Type: application/json' -H "Idempotency-Key: $(uuid4)" \
        -d "{\"sku\":\"$sku\",\"name\":\"Smoke\",\"price\":\"9.99\",\"currency\":\"EUR\",\"status\":\"ACTIVE\"}" $api/products)" = 201 ] \
        || { echo "smoke: create product failed: $(cat "$work/body")" >&2; exit 1; }
    id="$(sed -n 's/.*"id":"\([^"]*\)".*/\1/p' "$work/body")"
    [ "$(status $api/products/$id)" = 200 ] || { echo "smoke: read product failed" >&2; exit 1; }
    echo "smoke: product $sku created (201) and read back (200) through the gateway"
fi

# NetworkPolicy enforcement, from inside the gateway pod: its policy admits Valkey (positive
# control) but not PostgreSQL, which only the data-owning services may reach.
probe() { k exec deploy/api-gateway -- bash -c "timeout 5 bash -c 'exec 3<>/dev/tcp/$1/$2'" >/dev/null 2>&1; }
probe valkey 6379 || { echo "smoke: gateway cannot reach valkey:6379 (policy or DNS broken)" >&2; exit 1; }
if probe postgres 5432; then
    echo "smoke: NetworkPolicies NOT enforced (the gateway reached postgres:5432)" >&2; exit 1
fi
echo "smoke: NetworkPolicies enforced (gateway -> valkey allowed, gateway -> postgres denied)"
echo "smoke: PASSED"
