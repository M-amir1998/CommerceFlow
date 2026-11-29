# API gateway

The single public entrypoint (`services/api-gateway`, port 8080 on loopback). It is built on
Spring Cloud Gateway 2025.1 (WebFlux server) and is deliberately thin. It routes an allowlist,
rejects bad tokens early, rate-limits and adds request ids. It has no business logic and no database.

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
| Upstream connection pool | FIXED, `GATEWAY_UPSTREAM_MAX_CONNECTIONS` (default 200), 2 s acquire timeout |
| Upstream response timeout | `GATEWAY_RESPONSE_TIMEOUT`, default `10s` |
| Name resolution | JVM resolver (30 s cache) for upstreams and JWKS, not Reactor Netty's TTL-based cache; a recreated container is reachable again within about 30 s (`DnsConfig`) |
| Sessions | none (stateless security context, no request cache, no form, basic or logout endpoints) |
| Actuator | only `health` is exposed, with no details |

## Rate limiting (Redis token buckets)

`RateLimitFilter` runs on routed requests after authentication. Each policy is a token bucket
held in Redis and updated by one Lua script (`ratelimit/token-bucket.lua`). The script runs
atomically and uses the Redis server clock, so every gateway replica shares one bucket per key.
The limit is global, not per instance.

| Policy | Route | Key | Burst / sustained (default) | Redis unavailable |
|---|---|---|---|---|
| `order-write` | `POST /api/v1/orders` | token subject | 10 / 1 per s | **fail closed**: 503, `Retry-After: 1` |
| `order-read` | `GET /api/v1/orders...` | token subject | 60 / 20 per s | fail open, counted |
| `catalog-read` | catalog | client address (TCP peer) | 60 / 30 per s | fail open, counted |

- Over the limit: 429 problem+json with `Retry-After` (seconds until a token is available) and
  `X-RateLimit-Remaining` on every limited route. The upstream is not called.
- Order writes fail closed because they are the expensive path (database, outbox, saga). An
  unlimited burst during a limiter outage is worse than a short 503. Reads fail open, because
  refusing the catalog while a cache-class dependency is down would turn a partial outage into
  a full one.
- Keys are `cf:rl:v1:<policy>:<first 128 bits of SHA-256(subject or address)>`, so no raw user
  id or IP address is stored. Each key expires once its bucket would be full again.
- `X-Forwarded-For` is **not** trusted: any client can set it. Behind a proxy, enable
  forwarded-header handling explicitly; otherwise all clients would share the proxy's bucket.
- Redis deadline: 500 ms per decision (`GATEWAY_RL_REDIS_TIMEOUT`; raised from 200 ms after a measured burst refused valid orders, see docs/benchmarks/checkout-load.md). Metric: `gateway.ratelimit.decisions{policy, result}`
  with `result` = `allowed`, `limited`, `degraded_allowed` or `degraded_rejected`.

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
| `RateLimitIT` (5, real Redis 8.12) | Burst of 3 then 429 with `Retry-After` and problem+json, upstream called exactly 3 times; another subject unaffected; refill after the interval; catalog limited per client address; keys hashed, namespaced and expiring; two independent Redis clients (two replicas) granting exactly 10 of 40 concurrent attempts; Redis paused: order write 503 with no upstream call, catalog read 200, both counted |
| `CheckoutEndToEndIT.checkoutThroughTheGatewayWithRequestIds` | Real processes: browse the catalog, place an order and wait for CONFIRMED through the gateway only, with the client request id echoed; `/internal` and `/admin` give 403 through the gateway even with an admin token; anonymous POST gives 401 |

## Known limitations

- Locally, rate-limit buckets share one Redis instance with the product cache. Under memory
  pressure (`volatile-lru`) a bucket could be evicted, which resets that client's limit. See
  [caching.md](caching.md).
- TLS is terminated outside the gateway (ingress or a local reverse proxy). Locally it listens
  on plain HTTP on 127.0.0.1.
- There are no retries. Order placement is not retried at the edge: the client retries with
  the same `Idempotency-Key`, and the order service deduplicates.
