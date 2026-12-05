# ADR-0004: Identity token endpoints, gateway server variant, and DTO mapping

- **Status:** Accepted (Phase 1, 2026-12-06; resolves `PROJECT_SPEC.md` §18 Q4 and Q7 and the
  gateway variant deferred in ADR-0001)
- **Scope:** `identity-service`, `api-gateway`, all services' API layers

## Context

Phase 1 needs three decisions that the specification leaves to an ADR:

1. **Q7 — token endpoints.** Identity must issue user tokens (login, refresh) and service tokens
   (OAuth2 client credentials, §9.2) and publish a JWKS. Options: Spring Authorization Server
   (SAS), or minimal custom endpoints on Spring Security's JOSE support (Nimbus).
2. **Gateway variant.** Spring Cloud Gateway 5.1 ships a WebFlux server and a WebMVC server
   (ADR-0001 deferred the choice).
3. **Q4 — mapping.** AGENTS.md allows hand-written mappers or MapStruct, chosen project-wide.

## Decision

### 1. Minimal custom token endpoints (not Spring Authorization Server)

- Users authenticate with email + password at `POST /api/v1/auth/login`. This is not an OAuth2
  grant: the resource-owner password grant is deprecated, and a browser authorization-code
  flow is out of scope. SAS would add an authorization server whose main flows we do not use.
- `POST /oauth2/token` implements **only** the client-credentials grant (RFC 6749 §4.4):
  `client_secret_basic` authentication, an `audience` parameter naming the target service, and
  RFC 6749 §5.2 error codes (`invalid_client`, `invalid_request`, `invalid_scope`,
  `unsupported_grant_type`), plus `invalid_target` (RFC 8707) for a disallowed audience.
- Tokens are RS256 JWTs signed with Nimbus. The private key is a PEM file outside the repository
  (`infra/scripts/generate-jwt-keys.sh`). Rotation works through `kid`: the active key signs,
  and retired public keys stay in the JWKS (`dcp.identity.signing.previous-keys`) until their
  tokens have expired.
- A scope belongs to the service named by its first segment (`catalog.products.read` →
  `catalog-service`). Identity grants a scope only for that audience, so a token minted for one
  service can never carry another service's permissions.

**Consequences.** The code is small and fully covered by integration tests (token shape, every
error code, throttling). We own its correctness: there is no OIDC discovery, token
introspection or revocation endpoint. Access tokens are short-lived (users 15 min, services
5 min), so revocation relies on expiry; refresh tokens are revocable (rotation, reuse detection,
logout). Moving to SAS later changes only Identity, because services consume nothing but the
JWKS and the token claims.

### 2. WebFlux gateway server

`spring-cloud-starter-gateway-server-webflux` (5.1.0, managed by Spring Cloud 2026.0.0).

- It is the mature variant with the full filter set (`RequestSize`, retries, circuit breakers)
  and the reactive Redis client we use for the token-bucket rate limiter.
- A non-blocking edge holds many slow clients on a few threads, which suits the 8 GB budget.
- **Consequence:** the gateway cannot use `common-web`, which is servlet-only. The edge's user
  token rules (issuer, audience `dcp-api`, required claims, no `SERVICE` role) are therefore
  duplicated in `EdgeTokenValidators`. Both sets are covered by tests: the `common-web` security
  matrix and the gateway's rejected-token tests.

### 3. Hand-written mappers (no MapStruct)

DTOs are records with static `from(...)` factories next to the controllers.

- The mappings are small and explicit.
- There is no annotation processor and no generated code to review.
- Nothing is reflective (AGENTS.md forbids reflection-based mappers).

Revisit this if mapping code grows large in Phase 4–5.

## Alternatives rejected

- **SAS for service tokens only:** it still brings the whole authorization-server configuration
  for one grant.
- **Symmetric (HS256) tokens:** every service would need the signing secret, so any service could
  mint tokens.
- **WebMVC gateway:** it would let the gateway reuse `common-web`, but it is the newer variant with
  fewer filters, and its blocking I/O costs one thread per in-flight request at the edge.
