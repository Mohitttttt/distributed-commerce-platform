#!/usr/bin/env bash
# Provisions the RabbitMQ broker of the local Compose stack (PROJECT_SPEC.md §7.1, §7.5, ADR-0003):
#   1. imports the committed topology (vhost dcp, exchanges, quorum queues, bindings, policies);
#   2. grants the administrator full rights on dcp and removes the guest user if present;
#   3. creates or updates one least-privilege user per service: no tags, the permission matrix of
#      access-control.json, and explicit topic permissions on every exchange.
#
# Idempotent: safe to re-run; existing users get their password from .env re-applied.
#
# Secrets: every password is read from infra/docker/.env (never sourced: values are taken
# literally) and reaches `rabbitmqctl` on STANDARD INPUT only. No password is ever a command-line
# argument (visible in `ps`) or written to output. Every CLI call runs as the rabbitmq user: a root
# CLI call can create a root-owned Erlang cookie and crash the broker (ADR-0003).
#
# The matrix below must equal access-control.json; RabbitMqProvisioningScriptTest enforces that.
#
# Usage (from the repository root, with the stack up):  infra/docker/rabbitmq/provision.sh
set -euo pipefail

# Native path form: on Git Bash (Windows) `pwd -W` gives C:/..., which docker.exe understands even
# with MSYS path conversion disabled; elsewhere plain `pwd` is used.
script_dir="$(cd "$(dirname "$0")" && { pwd -W 2>/dev/null || pwd; })"
compose_dir="$(dirname "$script_dir")"
env_file="$compose_dir/.env"
vhost="dcp"

if [ ! -f "$env_file" ]; then
    echo "provision: $env_file not found (copy .env.example and set every value)" >&2
    exit 1
fi

# Value of KEY from .env, taken literally (no shell expansion, no quote processing).
env_value() {
    local key="$1" line
    line="$(grep -E "^${key}=" "$env_file" | tail -n 1 || true)"
    if [ -z "$line" ]; then
        echo "provision: $key is not set in $env_file" >&2
        exit 1
    fi
    line="${line#*=}"
    line="${line%$'\r'}"
    if [ -z "$line" ] || [ "$line" = "<replace-me>" ]; then
        echo "provision: $key in $env_file is empty or still a placeholder" >&2
        exit 1
    fi
    printf '%s' "$line"
}

compose() {
    docker compose --project-directory "$compose_dir" --env-file "$env_file" \
        -f "$compose_dir/docker-compose.yml" "$@"
}

# rabbitmqctl inside the broker container, as the rabbitmq user, stdin attached.
ctl() {
    MSYS_NO_PATHCONV=1 compose exec -T -u rabbitmq rabbitmq rabbitmqctl "$@"
}

user_exists() {
    ctl -q list_users --no-table-headers </dev/null | cut -f1 | grep -Fxq -- "$1"
}

# Creates the user, or re-applies its password if it exists. The password goes to stdin only.
upsert_user() {
    local user="$1" password="$2"
    case "$password" in
        *[!\ -~]*) echo "provision: password for $user must be printable ASCII (ADR-0003)" >&2; exit 1 ;;
    esac
    if user_exists "$user"; then
        printf '%s\n' "$password" | ctl -q change_password "$user" >/dev/null
        echo "provision: updated password of $user"
    else
        printf '%s\n' "$password" | ctl -q add_user "$user" >/dev/null
        echo "provision: created $user"
    fi
}

echo "provision: waiting for the broker"
for _ in $(seq 1 60); do
    if ctl -q await_startup </dev/null >/dev/null 2>&1; then break; fi
    sleep 3
done
ctl -q await_startup </dev/null >/dev/null

# --- 1. Topology ------------------------------------------------------------------------------
# The definitions file is copied in on stdin, so it needs no extra volume mount.
compose exec -T -u rabbitmq rabbitmq sh -c 'cat > /tmp/dcp-topology.json' < "$script_dir/topology.json"
ctl -q import_definitions /tmp/dcp-topology.json </dev/null
echo "provision: imported topology.json"

# --- 2. Administrator and guest ---------------------------------------------------------------
admin_user="$(env_value RABBITMQ_ADMIN_USER)"
ctl -q set_permissions -p "$vhost" "$admin_user" '.*' '.*' '.*' </dev/null
if user_exists guest; then
    ctl -q delete_user guest </dev/null
    echo "provision: deleted guest"
fi

# --- 3. Application users ---------------------------------------------------------------------
# Fields are separated by whitespace (the regexes contain '|' but never whitespace):
# user  password-variable  configure  write  read
permissions_matrix='
order-service  ORDER_RABBITMQ_PASSWORD  ^$  ^commerce\.(commands|events)$  ^order\.replies\.q$
inventory-service  INVENTORY_RABBITMQ_PASSWORD  ^$  ^commerce\.replies$  ^inventory\.(commands|events)\.q$
payment-service  PAYMENT_RABBITMQ_PASSWORD  ^$  ^commerce\.replies$  ^payment\.commands\.q$
catalog-service  CATALOG_RABBITMQ_PASSWORD  ^$  ^commerce\.events$  ^$
identity-service  IDENTITY_RABBITMQ_PASSWORD  ^$  ^commerce\.events$  ^$
notification-service  NOTIFICATION_RABBITMQ_PASSWORD  ^$  ^$  ^notification\.events\.q$
'
# user  exchange  write  read   (read is ^$: applications never bind)
topic_matrix='
order-service  commerce.commands  ^(inventory\.(reserve|commit|release|restock|fence)|payment\.(authorize|capture|void|refund|fence))$  ^$
order-service  commerce.replies  ^$  ^$
order-service  commerce.events  ^order\.(confirmed|rejected|cancelled|refunded|reconciliation-required)$  ^$
order-service  commerce.dlx  ^$  ^$
inventory-service  commerce.commands  ^$  ^$
inventory-service  commerce.replies  ^order\.inventory-(fenced|fence-rejected|reserved|reservation-failed|reservation-expired|committed|commit-failed|released|restocked|stale-command-rejected)$  ^$
inventory-service  commerce.events  ^$  ^$
inventory-service  commerce.dlx  ^$  ^$
payment-service  commerce.commands  ^$  ^$
payment-service  commerce.replies  ^order\.payment-(fenced|fence-rejected|authorized|declined|captured|capture-failed|voided|void-rejected|refunded|refund-failed|stale-command-rejected)$  ^$
payment-service  commerce.events  ^$  ^$
payment-service  commerce.dlx  ^$  ^$
catalog-service  commerce.commands  ^$  ^$
catalog-service  commerce.replies  ^$  ^$
catalog-service  commerce.events  ^catalog\.product-(created|updated|archived)$  ^$
catalog-service  commerce.dlx  ^$  ^$
identity-service  commerce.commands  ^$  ^$
identity-service  commerce.replies  ^$  ^$
identity-service  commerce.events  ^identity\.user-registered$  ^$
identity-service  commerce.dlx  ^$  ^$
notification-service  commerce.commands  ^$  ^$
notification-service  commerce.replies  ^$  ^$
notification-service  commerce.events  ^$  ^$
notification-service  commerce.dlx  ^$  ^$
'

while read -r user password_variable configure write read; do
    [ -n "$user" ] || continue
    upsert_user "$user" "$(env_value "$password_variable")"
    ctl -q set_user_tags "$user" </dev/null
    # Anything not in the matrix (e.g. from an earlier version) is cleared before re-granting.
    # Exits 0 when the user has none (verified on 4.4.1); any other failure stops the script.
    ctl -q clear_topic_permissions -p "$vhost" "$user" </dev/null
    ctl -q set_permissions -p "$vhost" "$user" "$configure" "$write" "$read" </dev/null
done <<< "$permissions_matrix"

while read -r user exchange write read; do
    [ -n "$user" ] || continue
    ctl -q set_topic_permissions -p "$vhost" "$user" "$exchange" "$write" "$read" </dev/null
done <<< "$topic_matrix"

# --- 4. Verify: the broker's grants on dcp must equal the matrix exactly ------------------------
expected_permissions="$( { printf '%s\t.*\t.*\t.*\n' "$admin_user"
    while read -r user _ configure write read; do
        if [ -n "$user" ]; then printf '%s\t%s\t%s\t%s\n' "$user" "$configure" "$write" "$read"; fi
    done <<< "$permissions_matrix"; } | LC_ALL=C sort)"
expected_topics="$(while read -r user exchange write read; do
        if [ -n "$user" ]; then printf '%s\t%s\t%s\t%s\n' "$user" "$exchange" "$write" "$read"; fi
    done <<< "$topic_matrix" | LC_ALL=C sort)"
actual_permissions="$(ctl -q list_permissions -p "$vhost" --no-table-headers </dev/null | tr -d '\r' | LC_ALL=C sort)"
actual_topics="$(ctl -q list_topic_permissions -p "$vhost" --no-table-headers </dev/null | tr -d '\r' | LC_ALL=C sort)"
if [ "$actual_permissions" != "$expected_permissions" ] || [ "$actual_topics" != "$expected_topics" ]; then
    echo "provision: VERIFY FAILED: broker permissions on $vhost differ from the approved matrix" >&2
    diff <(printf '%s\n' "$expected_permissions") <(printf '%s\n' "$actual_permissions") >&2 || true
    diff <(printf '%s\n' "$expected_topics") <(printf '%s\n' "$actual_topics") >&2 || true
    exit 1
fi
if ctl -q list_users --no-table-headers </dev/null | cut -f1 | grep -Fxq guest; then
    echo "provision: VERIFY FAILED: guest user exists" >&2
    exit 1
fi
echo "provision: verified permissions and topic permissions on $vhost against the matrix"
echo "provision: done ($(printf '%s\n' "$permissions_matrix" | grep -c 'RABBITMQ_PASSWORD') application users)"
