# Runbook: rotating JWT signing keys, service client secrets and broker passwords

**Spec:** PROJECT_SPEC.md §9.1, §9.2, §9.4; ADR-0004.
**Secrets live only in `infra/docker/.env` (git-ignored) or the deployment's secret store, never in
the repository.**

## 1. JWT signing key (Identity)

Identity signs access, refresh and service tokens with one active RSA key. Its JWKS
(`/.well-known/jwks.json`) publishes the active key and every key listed under
`dcp.identity.signing.previous-keys`. Resource servers cache the JWKS and refetch it when they
see an unknown `kid`.

Rotation without rejecting valid tokens:

1. Generate the new pair outside the repository:
   ```bash
   infra/scripts/generate-jwt-keys.sh ../dcp-keys            # prints JWT_SIGNING_KEY_PATH / _ID
   ```
2. Configure Identity with the new key as active and the old public key as previous:
   ```bash
   JWT_SIGNING_KEY_PATH=../dcp-keys/<new-kid>-private.pem
   JWT_SIGNING_KEY_ID=<new-kid>
   DCP_IDENTITY_SIGNING_PREVIOUSKEYS_0_KEYID=<old-kid>
   DCP_IDENTITY_SIGNING_PREVIOUSKEYS_0_PUBLICKEYPATH=../dcp-keys/<old-kid>-public.pem
   ```
3. Restart Identity. Check that the JWKS lists both `kid`s:
   `curl -s localhost:8081/.well-known/jwks.json`.
4. Wait for the longest-lived token signed by the old key to expire. Refresh tokens are opaque
   database rows (`refresh_tokens`), not JWTs. So the binding lifetime is that of the access
   tokens (15 minutes), plus a margin for resource servers that cache the JWKS.
5. Remove the `previous-keys` entry, restart Identity, and destroy the old private key.

**Compromised key:** skip the overlap. Rotate with no `previous-keys`, which invalidates every
outstanding access and service token at once. Refresh tokens are not signed by the key, so they
stay valid; revoke them as well if the incident may have exposed them.

## 2. Service client secrets (client-credentials grant)

Each service (`order-service`, ...) holds `<SERVICE>_CLIENT_SECRET`. Identity stores only a BCrypt
hash, re-hashed at startup when the configured value changes. There is one secret per client, so
rotation has a short window in which **new** token requests from the client fail:

1. Generate a value of at least 24 printable ASCII characters (Identity refuses shorter ones).
2. Set it for **both** Identity and the client service.
3. Restart Identity, then the client service immediately. Service tokens already issued stay
   valid until they expire (5 minutes), so in-flight calls keep working. Order's catalog lookup
   (F18) answers `503` with `Retry-After` during the gap; reconciliation queries retry on their
   next run.
4. Verify: the client's internal calls succeed (no `401` in its logs), and
   `POST /oauth2/token` with the old secret returns `401`.

## 3. RabbitMQ passwords

Each service has its own broker user; the administrator has another.

1. Change `RABBITMQ_<SERVICE>_PASSWORD` (or `RABBITMQ_ADMIN_PASSWORD`) in `infra/docker/.env`.
2. Run `infra/docker/rabbitmq/provision.sh`. It re-applies every password from `.env` (passwords
   go over stdin only, never on a command line).
3. Restart the affected service. Its existing connection stays authenticated until it reconnects.
   Messages written meanwhile wait in its outbox.

## 4. Database role passwords

Change the role's password in PostgreSQL (`ALTER ROLE ... PASSWORD ...` as the superuser) and in
`.env`, then restart the service. Hikari opens new connections with the new password, and existing
connections keep working until they are recycled.

## Verify after any rotation

- `ServiceDown` and `HighErrorRate` stay quiet.
- `rate_limit_rejections_total` and `login_lockouts_total` show no unusual jump.
- One end-to-end order succeeds: `./mvnw -Pe2e -pl e2e-tests verify` against the running stack.
