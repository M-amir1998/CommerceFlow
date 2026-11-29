# ADR 0009: Every service is an OIDC resource server; one versioned Keycloak realm

- Status: accepted
- Date: 2026-11-29

## Context

Until milestone 9 only the order service validated tokens. The product, inventory, payment and
notification admin routes relied on binding to loopback. A gateway (milestone 9, part 3) will
become the public entrypoint. The question was whether the services may then trust the gateway.

Options considered:

1. **Gateway-only authentication.** Services trust any request that reaches them. One
   misrouted port, a debug tunnel or a compromised neighbour gives full admin access.
2. **Gateway passes identity headers** (for example `X-User-Id`). This works only if no one else
   can reach the service, and the header becomes a forgeable credential.
3. **Every service validates the bearer JWT itself** (signature, issuer, audience, expiry) and
   applies its own route rules. The gateway validates too, as an early filter, but it is not the
   only check.

## Decision

- **Option 3.** Each HTTP service is a Spring Security OAuth2 resource server. The shared
  `libs/security` module (`security-support`) holds only the baseline: Keycloak realm-role mapping
  (`realm_access.roles` to `ROLE_*`, lower-case platform-shaped names only), stateless sessions,
  and no CSRF, Basic or form login. Route rules stay in each service and end in `denyAll()`.
- **Audience is required** (`commerceflow-api`), so a token issued by the same realm for
  another API is rejected.
- **Roles:** `customer`, `catalog-admin`, `inventory-admin`, `operations-admin`, and
  `internal-service` for the internal reservation API (never routed by the gateway).
- **Catalog reads are public.** Prices and names are not secret, and the order service reads
  them without a user token.
- **One versioned realm import** (`deployment/keycloak/realm-commerceflow.json`):
  - a public PKCE client for people;
  - two confidential client-credential clients for automation, one admin and one customer;
  - two demo users.
  Every secret and password is an environment placeholder resolved at import. None is
  committed.
- **Direct access grants (password grant) are disabled** on every client.

## Consequences

- A request that bypasses the gateway is still authenticated and authorized. The end-to-end
  suite proves this per service with forged, expired, misaddressed and unsigned tokens.
- Services fetch the issuer's keys lazily. A service starts while Keycloak is down; requests
  fail with 401 until the keys are reachable.
- Development mode only: Keycloak runs `start-dev` (embedded database, plain HTTP on loopback).
  A production deployment would need a real database, TLS, a hostname and secret management.
  None of that is claimed here.
- Service-to-service calls are mostly Kafka messages. Kafka has no authentication in this local
  topology (documented as a development limitation). The one synchronous call, order to
  catalog, targets a public read route.
