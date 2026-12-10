#!/usr/bin/env bash
# Writes infra/docker/.env for an ephemeral CI stack (Phase 9, ADR-0011): every <replace-me>
# placeholder of .env.example becomes a fresh random value, and a throwaway JWT signing key is
# generated outside the repository. Nothing here is a real credential; it lives for one job.
#
#   infra/ci/make-env.sh <key-directory-outside-the-repository>
set -euo pipefail
root="$(cd "$(dirname "$0")/../.." && pwd)"
key_dir="${1:?usage: $0 <key-directory>}"
env_file="$root/infra/docker/.env"
[ -e "$env_file" ] && { echo "make-env: $env_file exists; refusing to overwrite" >&2; exit 1; }

kid="ci-$(openssl rand -hex 4)"
"$root/infra/scripts/generate-jwt-keys.sh" "$key_dir" "$kid" >/dev/null
# The services image runs as uid 10001; Compose bind-mounts the secret with its host mode.
chmod 644 "$key_dir/$kid-private.pem"

umask 077
while IFS= read -r line || [ -n "$line" ]; do
    case "$line" in
        *'=<replace-me>') echo "${line%%=*}=$(openssl rand -hex 24)" ;;
        JWT_SIGNING_KEY_PATH=*) echo "JWT_SIGNING_KEY_PATH=$key_dir/$kid-private.pem" ;;
        JWT_SIGNING_KEY_ID=*) echo "JWT_SIGNING_KEY_ID=$kid" ;;
        IDENTITY_BOOTSTRAP_ADMIN_EMAIL=*) echo "IDENTITY_BOOTSTRAP_ADMIN_EMAIL=admin@dcp.local" ;;
        IDENTITY_BOOTSTRAP_ADMIN_PASSWORD=*) echo "IDENTITY_BOOTSTRAP_ADMIN_PASSWORD=Ci-$(openssl rand -hex 16)" ;;
        *) echo "$line" ;;
    esac
done < "$root/.env.example" > "$env_file"
echo "JWT_SIGNING_KEY_FILE=$key_dir/$kid-private.pem" >> "$env_file"
grep -q '<replace-me>\|<path-outside' "$env_file" && { echo "make-env: placeholder left" >&2; exit 1; }
echo "make-env: wrote $env_file (key id $kid)"
