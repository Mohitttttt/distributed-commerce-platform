#!/usr/bin/env bash
# Generates Identity's JWT signing key pair (PROJECT_SPEC.md §4.2, §9.1) OUTSIDE the repository.
#
#   infra/scripts/generate-jwt-keys.sh <output-directory> [key-id]
#
# Writes <dir>/<kid>-private.pem (PKCS#8, RSA 3072, mode 600) and <dir>/<kid>-public.pem, then
# prints the two .env lines to set. Key rotation: generate a new pair, set it as the active key,
# and list the old public key under dcp.identity.signing.previous-keys until every token it
# signed has expired (access tokens: 15 minutes).
set -euo pipefail

if [ $# -lt 1 ]; then
    echo "usage: $0 <output-directory> [key-id]" >&2
    exit 2
fi
out_dir="$1"
kid="${2:-dcp-$(date -u +%Y%m%d)-$(openssl rand -hex 4)}"
repo_root="$(cd "$(dirname "$0")/../.." && pwd)"

mkdir -p "$out_dir"
out_dir="$(cd "$out_dir" && pwd)"
case "$out_dir/" in
    "$repo_root"/*) echo "Refusing to write keys inside the repository ($repo_root)" >&2; exit 1 ;;
esac

private_key="$out_dir/$kid-private.pem"
public_key="$out_dir/$kid-public.pem"
if [ -e "$private_key" ]; then
    echo "$private_key already exists; choose another key id" >&2
    exit 1
fi

umask 077
openssl genpkey -quiet -algorithm RSA -pkeyopt rsa_keygen_bits:3072 -out "$private_key"
openssl pkey -in "$private_key" -pubout -out "$public_key"
chmod 600 "$private_key"

# Under Git Bash on Windows, print the native path the JVM can open (as provision.sh does).
native_dir="$(cd "$out_dir" && (pwd -W 2>/dev/null || pwd))"
echo "Generated key $kid"
echo "JWT_SIGNING_KEY_PATH=$native_dir/$kid-private.pem"
echo "JWT_SIGNING_KEY_ID=$kid"
