# API gateway

The single public entrypoint (`services/api-gateway`, port 8080 on loopback). It is built on
Spring Cloud Gateway 2025.1 (WebFlux server) and is deliberately thin. It routes an allowlist,
rejects bad tokens early and adds request ids. It has no business logic and no database.

## Routes (allowlist)

| Route | Methods | Upstream | Edge rule |
|---|---|---|---|
| `/api/v1/products`, `/api/v1/products/**` | GET, HEAD | product-service | public |
| `/api/v1/orders` | POST, GET | order-service | valid token |
| `/api/v1/orders/{id}` | GET | order-service | valid token |
| anything else (`/internal/**`, `/api/v1/admin/**`, every `/actuator/**` except the gateway's own health) | n/a | none | 401 without a token, 403 with one |

The admin and internal APIs are reachable only on the service ports, which are bound to
loopback or to the cluster network. They are never exposed through the gateway.

## Two layers of authorization

```mermaid
flowchart LR
  C[Client] -->|Bearer JWT| G[Gateway]
  G -->|valid signature, issuer, audience, expiry?| G
  G -->|same Authorization header| S[Service]
  S -->|validates again, then roles and ownership| S
```

- **Gateway:** checks authentication only. The JWT must be signed by the realm key and carry
  the right issuer, the audience `commerceflow-api` and a time inside its validity window.
  Forged, expired or misaddressed tokens stop at the edge and never reach a service.
- **Services:** validate the token again, independently, and apply roles and resource
  ownership (see [security.md](security.md)). The gateway does not decide roles, so a
  misconfigured gateway cannot grant access.

## Edge hardening

| Control | Setting |
|---|---|
| Cookies | `RemoveRequestHeader=Cookie` on every route. Authentication uses bearer tokens only, so CSRF does not apply. |
| Request body | `RequestSize` 64 KB, then 413 before the upstream is called |
| Request headers | `server.max-http-request-header-size: 16KB` |
| Upstream connect timeout | `GATEWAY_CONNECT_TIMEOUT_MS`, default 2000 |
| Upstream response timeout | `GATEWAY_RESPONSE_TIMEOUT`, default `10s` |
| Sessions | none (stateless security context, no request cache, no form, basic or logout endpoints) |
| Actuator | only `health` is exposed, with no details |

## Request ids

`RequestIdFilter` runs before security (`@Order(-200)`), so rejected requests carry an id too.

- A client `X-Request-Id` matching `[A-Za-z0-9._-]{8,64}` is kept. Anything else is replaced
  with a UUID, which prevents log injection and unbounded values.
- The id is forwarded to the upstream and returned on the response. Every gateway error body
  includes it.

## Error mapping

`UpstreamErrorHandler` returns RFC 9457 `application/problem+json` with no stack traces,
exception messages or upstream hostnames.

| Failure | Status |
|---|---|
| Upstream response timeout | 504 |
| Upstream unreachable (connection refused, unknown host) | 503 |
| Upstream connection reset or other I/O failure | 502 |
| Framework-chosen status (for example 404 for no matching route, 413) | kept |

## Evidence

| Test | What it proves |
|---|---|
| `GatewayIT` (7, WireMock upstream and issuer) | Public catalog routed with a generated request id and no cookies; safe request id kept, unsafe one replaced; orders need a valid token at the edge (missing, wrong-audience, wrong-issuer and expired tokens give 401 with zero upstream calls), and the token is forwarded; admin, internal and actuator paths never routed; oversized body gives 413 before the upstream; slow upstream gives 504 and a reset gives 502 as problem+json; unreachable is classified as 503 |
| `CheckoutEndToEndIT.checkoutThroughTheGatewayWithRequestIds` | Real processes: browse the catalog, place an order and wait for CONFIRMED through the gateway only, with the client request id echoed; `/internal` and `/admin` give 403 through the gateway even with an admin token; anonymous POST gives 401 |

## Known limitations

- No rate limiting yet. Planned for milestone 10, using Redis.
- TLS is terminated outside the gateway (ingress or a local reverse proxy). Locally it listens
  on plain HTTP on 127.0.0.1.
- There are no retries. Order placement is not retried at the edge: the client retries with
  the same `Idempotency-Key`, and the order service deduplicates.
