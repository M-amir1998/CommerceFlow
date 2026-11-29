# ADR 0011: Redis only for the read cache and rate limits, with declared failure modes

- Status: accepted
- Date: 2026-11-29

## Context

Two features benefit from a fast shared store: caching single-product reads, and rate limiting
across gateway replicas (an in-memory counter per replica is not a global limit). Redis is a
natural fit, but making it a dependency of the checkout path would add a failure mode to the
most important flow, and caching prices risks charging from stale data.

## Decision

- **Redis is never a source of truth:** no persistence, every key has a TTL, losing all of it
  loses no data. Orders, stock and payments never touch it.
- **Cache-aside for `GET /products/{id}` only.** Order pricing (`/lookup`) and admin reads always
  read PostgreSQL. Eviction happens after commit. The TTL (30 s) bounds staleness, including after
  a failed eviction, which is tested on purpose.
- **The cache fails open** (reads go to PostgreSQL), behind a circuit breaker so an outage costs
  one short timeout per request only until the breaker opens.
- **Rate limiting uses a token bucket in one Lua script** on the Redis clock, so all replicas
  share a bucket. Order writes **fail closed** (503 with `Retry-After`): an unlimited burst during
  an outage is worse than a short refusal on the expensive path. Reads **fail open**, counted.
- Keys are namespaced and versioned, and hold hashes of subjects or addresses, never raw ids.

## Consequences

- A Redis outage degrades latency for product pages and blocks new orders at the edge for its
  duration. Nothing is lost or double-processed. Both behaviors are tested against a paused Redis.
- Fail-closed needs a realistic deadline: on a 1-CPU gateway, 200 ms refused valid orders under
  bursts. 500 ms did not (measured; see docs/benchmarks/checkout-load.md).
- Locally, cache and rate-limit keys share one instance with `volatile-lru`. A production setup
  would separate them so cache pressure cannot evict rate-limit buckets.
