#!/usr/bin/env bash
# A guided demo through the gateway (README "Demo"). Needs the running stack (Compose `services`
# profile or e2e-tests/scripts/host-services.sh start-all) and infra/docker/.env for the bootstrap
# administrator. Each step prints the order's final state; with the observability profile and
# DCP_TRACING_EXPORT_ENABLED=true every order is one trace in Jaeger.
#
#   infra/demo.sh [gateway-url]          default http://localhost:8080
#
# Scenarios (all deterministic):
#   1. confirmed      stock reserved, payment authorized and captured, stock committed
#   2. out of stock   inventory rejects the reservation: REJECTED, no payment
#   3. declined       the payment simulator declines 666.66: compensation, CANCELLED
#   4. refunded       an administrator refunds the confirmed order: REFUNDED
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
gw="${1:-http://localhost:8080}"; api="$gw/api/v1"
env_file="$root/infra/docker/.env"
[ -f "$env_file" ] || { echo "demo: $env_file not found" >&2; exit 1; }
value() { sed -n "s/^$1=//p" "$env_file" | tr -d '\r' | tail -1; }
admin_email="${E2E_ADMIN_EMAIL:-$(value IDENTITY_BOOTSTRAP_ADMIN_EMAIL)}"
admin_password="${E2E_ADMIN_PASSWORD:-$(value IDENTITY_BOOTSTRAP_ADMIN_PASSWORD)}"

work="$(mktemp -d)"; trap 'rm -rf "$work"' EXIT
uuid() { od -An -N16 -tx1 /dev/urandom | tr -d ' \n' | sed -E 's/^(.{8})(.{4}).(.{3}).(.{3})(.{12})$/\1-\2-4\3-a\4-\5/'; }
# First occurrence of a string field: the body's own id and status come before nested ones.
field() { grep -o "\"$1\":\"[^\"]*\"" "$work/body" | head -1 | cut -d'"' -f4; }
# call METHOD PATH TOKEN [JSON-BODY]  -> HTTP status; body in $work/body
call() {
    local args=(-s -o "$work/body" -w '%{http_code}' -X "$1" -H 'Content-Type: application/json' -H "Idempotency-Key: $(uuid)")
    [ -n "$3" ] && args+=(-H "Authorization: Bearer $3")
    [ -n "${4:-}" ] && { printf '%s' "$4" > "$work/req"; args+=(--data-binary @"$work/req"); }
    curl "${args[@]}" "$api$2"
}
expect() { local got="$1" want="$2" what="$3"; [ "$got" = "$want" ] || { echo "demo: $what returned $got: $(cat "$work/body")" >&2; exit 1; }; }
login() {
    printf '{"email":"%s","password":"%s"}' "$1" "$2" > "$work/login"
    expect "$(curl -s -o "$work/body" -w '%{http_code}' -H 'Content-Type: application/json' --data-binary @"$work/login" "$api/auth/login")" 200 "login $1"
    field accessToken
}

echo "== Demo against $gw"
curl -sf -o /dev/null "$gw/actuator/health" || { echo "demo: gateway not reachable at $gw" >&2; exit 1; }
admin="$(login "$admin_email" "$admin_password")"
echo "   administrator logged in"
email="demo-$(date +%s)@dcp.local"; password="Demo-$(uuid)"
expect "$(call POST /auth/register "" "{\"email\":\"$email\",\"password\":\"$password\"}")" 202 register
customer="$(login "$email" "$password")"
echo "   customer $email registered and logged in"

product() {   # product PRICE STOCK -> "id sku"
    local sku="DEMO-$(uuid | cut -c1-8 | tr a-f A-F)"
    expect "$(call POST /products "$admin" "{\"sku\":\"$sku\",\"name\":\"Demo $sku\",\"price\":\"$1\",\"currency\":\"EUR\",\"status\":\"ACTIVE\"}")" 201 "create product"
    local id; id="$(field id)"
    # ProductCreated reaches Inventory through the outbox and RabbitMQ: retry until it has arrived.
    for _ in $(seq 1 60); do
        local s; s="$(call POST "/inventory/$sku/adjustments" "$admin" "{\"type\":\"RESTOCK\",\"quantityDelta\":$2,\"reason\":\"demo\"}")"
        [ "$s" = 404 ] || { [ "$s" = 200 ] || [ "$s" = 201 ] || expect "$s" 200 restock; break; }
        sleep 1
    done
    echo "$id $sku"
}
order() {     # order PRODUCT-ID QUANTITY -> order id
    expect "$(call POST /orders "$customer" "{\"lines\":[{\"productId\":\"$1\",\"quantity\":$2}]}")" 202 "place order"
    field id
}
await() {     # await ORDER-ID [FINAL-STATES] -> status once final
    local status="" final="${2:-CONFIRMED|REJECTED|CANCELLED|REFUNDED}"
    for _ in $(seq 1 120); do
        call GET "/orders/$1" "$customer" >/dev/null
        status="$(field status)"
        [[ "|$final|" == *"|$status|"* ]] && break
        sleep 1
    done
    echo "$status"
}

read -r widget widget_sku <<<"$(product 19.99 5)"
read -r gadget gadget_sku <<<"$(product 333.33 5)"
echo "   products $widget_sku (19.99, 5 in stock) and $gadget_sku (333.33, 5 in stock) created and restocked"

echo "== 1. Confirmed order: 2 x $widget_sku"
o1="$(order "$widget" 2)"; echo "   order $o1 -> $(await "$o1")"
echo "== 2. Out of stock: 9 x $widget_sku (3 left)"
o2="$(order "$widget" 9)"; echo "   order $o2 -> $(await "$o2")"
echo "== 3. Payment declined: 2 x $gadget_sku = 666.66 (the simulator declines this amount)"
o3="$(order "$gadget" 2)"; echo "   order $o3 -> $(await "$o3")"
echo "== 4. Admin refund of order $o1"
expect "$(call POST "/admin/orders/$o1/refund" "$admin" '{}')" 202 "refund"
echo "   order $o1 -> $(await "$o1" REFUNDED)"
call GET "/inventory/$widget_sku" "$admin" >/dev/null
echo "== Stock of $widget_sku now: $(cat "$work/body")"
cat <<EOF

Follow the orders:
  Jaeger      http://localhost:16686   (service api-gateway, operation POST /api/v1/orders)
  Grafana     http://localhost:3000    (dashboards: Platform overview, Order saga, Messaging health)
  RabbitMQ    http://localhost:15672   (queues *.commands.q / *.events.q and their DLQs)
EOF
