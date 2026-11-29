# Security: identity, tokens and route rules

> Status (milestone 9, part 2): every HTTP service validates Keycloak tokens itself. The gateway
> (part 3) will add an early check, but it is not the only one. See
> [ADR 0009](../adr/0009-oidc-resource-servers-and-keycloak-realm.md).

## Token validation (every service)

| Check | Where | Failure |
|---|---|---|
| Signature (RS256, keys from the issuer's JWKS) | Spring Security resource server | 401 |
| Issuer equals `OIDC_ISSUER_URI` | same | 401 |
| Audience contains `commerceflow-api` (`OIDC_AUDIENCE`) | same | 401 |
| Not expired (`exp`, `nbf`) | same | 401 |
| `alg: none` or a tampered payload | same | 401 |
| Role present for the route | each service's `SecurityConfig` | 403 |

Roles come from `realm_access.roles`. Only lower-case names of the platform's shape are mapped
(`KeycloakRolesConverter`). Built-in roles such as `offline_access`, scopes and client roles
never grant anything. The principal is the token subject. The order service uses it as the
customer id, and no header or body field can override it.

## Route rules

| Service | Route | Rule |
|---|---|---|
| all | `/actuator/health/**`, `/v3/api-docs/**` | anonymous |
| all | anything not listed | denied (401 without a token, 403 with one) |
| product | `GET /api/v1/products/**` | anonymous (public catalog; the order service reads it without a user token) |
| product | `/api/v1/admin/**` | `catalog-admin` |
| inventory | `/api/v1/admin/**` | `inventory-admin` |
| inventory | `/internal/**` | `internal-service` (never routed by the gateway) |
| order | `POST`/`GET /api/v1/orders` | `customer` (own orders only; another customer's order is 404) |
| order | `GET /api/v1/orders/{id}` | `customer` (owner) or `operations-admin` |
| order | `/api/v1/admin/**` (saga inspect and retry) | `operations-admin` |
| payment | `/api/v1/admin/**` (read-only view) | `operations-admin` |
| notification | `/api/v1/admin/**` (read-only view) | `operations-admin` |

All services are stateless: no session or cookies, so CSRF does not apply. Basic and form login
are disabled. Services bind to `127.0.0.1` by default.

## Keycloak realm (`deployment/keycloak/realm-commerceflow.json`)

| Client | Type | Purpose |
|---|---|---|
| `commerceflow-web` | public, authorization code + PKCE (S256) | people; loopback redirect URIs only |
| `commerceflow-ci-admin` | confidential, client credentials | automation with `catalog-admin`, `inventory-admin`, `operations-admin` |
| `commerceflow-ci-customer` | confidential, client credentials | automation acting as a synthetic customer |

- Users `demo-customer` and `demo-operator` are synthetic.
- Direct access (password) grants are disabled on every client.
- Access tokens live 5 minutes. Refresh tokens are rotated (`revokeRefreshToken`).
- Brute-force protection is on. The password policy is length 12 and not the username.
- Client secrets and demo passwords are placeholders (`${KC_CI_ADMIN_SECRET}` and so on).
  Keycloak resolves them from the environment at import time; `scripts/init-env.*` generates
  random values into the git-ignored `.env`.

### Local use

```bash
scripts/init-env.sh                          # adds KC_* secrets to .env (values never printed)
docker compose up -d --wait keycloak         # about 80 s to healthy; about 590 MiB
# A token for automation (prints only the HTTP status and the claims you ask for):
#   POST http://127.0.0.1:8180/realms/commerceflow/protocol/openid-connect/token
#   grant_type=client_credentials, client_id=commerceflow-ci-admin, client_secret=$KC_CI_ADMIN_SECRET
```

`KC_HOSTNAME` pins the issuer to `http://127.0.0.1:8180/realms/commerceflow`, so a token fetched
on the host validates in every service. The admin console uses the bootstrap admin from `.env`.

**Development mode only:** `start-dev`, an embedded database, plain HTTP on loopback. There is
no production hardening and none is claimed.

## Evidence

| Test | What it proves |
|---|---|
| `KeycloakRolesConverterTest` (3) | Role mapping; built-in, malformed and non-string roles ignored; scopes are not roles |
| `ProductSecurityIT`, `InventorySecurityIT`, `PaymentSecurityIT`, `NotificationSecurityIT` | Per route: anonymous 401, wrong role 403, right role allowed; undeclared routes and actuator endpoints denied |
| `OrderApiIT`, `SagaAdminApiIT` | Customer, ownership (404 for others) and operations rules |
| `CheckoutEndToEndIT.everyServiceRejectsForgedExpiredOrMisaddressedTokens` | All five service processes, real token decoding: wrong audience, wrong issuer, expired, foreign key and `alg: none` give 401; valid customer token on admin routes gives 403 |
| `KeycloakRealmIT` (3) | The real Keycloak 26.8.2 image with this realm: issuer, audience, exact roles and 300 s lifetime; wrong secret 401; password and client-credential grants refused on the public client; product-service accepts the admin token (201), forbids the customer token (403) and rejects a tampered token (401) |

## Gateway

The API gateway is the only public entrypoint. It checks authentication only, using the same
issuer and audience, and forwards the bearer token unchanged. Roles and ownership stay in the
services, and `/internal/**`, `/api/v1/admin/**` and service actuators are not routed. See
[gateway.md](gateway.md).

## Known limitations

- Kafka has no authentication or TLS in the local topology. Any local process could publish to
  a topic. Consumers validate every message (allowlist, schema version, size limit), but
  message origin is not authenticated.
- `internal-service` tokens are not yet issued to a real caller. No service calls the internal
  reservation API; the saga uses Kafka.
- Rate limits (gateway, Redis) apply to public traffic only. The service ports are not rate
  limited and must not be exposed.
