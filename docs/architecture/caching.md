# Caching and Redis

Redis 8.12 (`compose.yaml`, pinned digest) is used for two things only: a read cache for single
products, and the gateway's rate-limit buckets ([gateway.md](gateway.md#rate-limiting-redis-token-buckets)). It is **never a source of truth**. It has no
persistence (`--save ""`, no AOF), every key has a TTL, and losing all of Redis loses no data.
Orders, stock and payments never touch it.

## Product read cache (cache-aside)

```mermaid
sequenceDiagram
  participant C as Client
  participant P as product-service
  participant R as Redis
  participant DB as PostgreSQL
  C->>P: GET /api/v1/products/{id}
  P->>R: GET cf:catalog:product:v1:{id}
  alt hit
    R-->>P: JSON (format v1)
  else miss, error or breaker open
    P->>DB: SELECT (short read-only transaction)
    P->>R: SET ... EX 30 (skipped while the breaker is open)
  end
  P-->>C: 200 + ETag
  Note over P,DB: Admin change: UPDATE commits, then DEL key (after-commit listener)
```

| Decision | Choice and reason |
|---|---|
| What is cached | `GET /api/v1/products/{id}` only, which is the public product page |
| What is not cached | The SKU and batch lookups, which the order service uses to price orders: an order must never be priced from a stale entry. Admin reads need the current version for `If-Match`. The list endpoint has unbounded key combinations and no clean invalidation. |
| Key | `cf:catalog:product:v1:<uuid>`: namespaced (separate from `cf:rl:...` rate-limit keys) and versioned (a format change bumps `v1`, so old entries are ignored) |
| Value | JSON with a format field `v`. Anything unreadable, or with the wrong format or id, is counted as `corrupt`, deleted and read from PostgreSQL |
| TTL | `CATALOG_CACHE_TTL`, default 30 s. This is the upper bound on staleness, including after a failed eviction |
| Size bound | TTL plus the Redis limit `maxmemory 64mb`, `maxmemory-policy volatile-lru` (only keys with a TTL can be evicted, which is all of them) |
| Invalidation | `ProductChanged` is published inside the write transaction and handled **after commit**. A rolled-back change never evicts. Creation evicts nothing, because a new product cannot be cached yet |
| Redis timeouts | 250 ms command and connect timeouts |
| Redis outage | Fail open to PostgreSQL. A Resilience4j circuit breaker (count window 20, at least 5 calls, 50% failures) opens and skips Redis for 10 s, then lets 2 trial calls through |
| Health | Redis is optional for this service, so its health indicator is disabled. An outage costs latency, not readiness |

### Staleness, stated plainly

The cache can serve old data. The cases are:

1. **Change behind the service's back.** A direct SQL update is not evicted. It is visible after at
   most the TTL. `ProductCacheIT.aMissFillsTheCache...` shows this on purpose.
2. **Failed eviction.** If Redis refuses or loses the `DEL`, the old entry lives until its TTL.
   The failure is counted (`catalog.cache.evictions{result=error}`) and logged with the product
   id. `ProductCacheIT.aFailedEvictionLeavesAStaleEntryForAtMostTheTtl` makes Redis refuse `DEL`
   with an ACL and observes the stale read, then the fresh one.
3. **Read and write race.** A reader that loaded the old row just before a change commits can
   write it back after the eviction. The TTL bounds this too. It is the classic cache-aside race,
   not handled further because the cached page is informational: prices for orders come from
   PostgreSQL.
4. **A timed-out eviction may still apply.** When a `DEL` times out on a slow Redis, it may
   already be in the socket and run later. The code counts it as failed, but the entry may in
   fact be gone. This errs on the safe side.

### Metrics

| Metric | Tags |
|---|---|
| `catalog.cache.requests` | `result` = `hit`, `miss`, `error`, `bypass` (breaker open) or `corrupt` |
| `catalog.cache.evictions` | `result` = `ok` or `error` |
| `resilience4j.circuitbreaker.state`, `resilience4j.circuitbreaker.calls` | `name=catalog-cache` |

Breaker state transitions are logged at WARN (`Catalog cache circuit breaker: State transition from CLOSED to OPEN`).

### Evidence

`ProductCacheIT` (5, real Redis 8.12 and PostgreSQL 18):

| Test | Shows |
|---|---|
| `aMissFillsTheCacheWithATtlAndTheNextReadDoesNotTouchTheDatabase` | The fill sets a TTL. The hit returns the cached row although the database row changed, which proves no database read. The TTL ends the staleness |
| `aCommittedChangeEvictsAndARolledBackOneDoesNot` | A stale `If-Match` (rollback) leaves the entry. A committed update removes it, and the next read has the new name, price and version |
| `anUnreadableEntryIsDroppedAndTheDatabaseAnswers` | Garbage in Redis gives a correct answer, a `corrupt` count and a refilled entry |
| `aRedisOutageDegradesToTheDatabaseAndTheBreakerSkipsRedisUntilItRecovers` | Redis paused: reads still succeed and the breaker opens. 10 bypassed reads take less than 1.5 s (versus 10 x 250 ms timeouts). After unpausing, the breaker closes again |
| `aFailedEvictionLeavesAStaleEntryForAtMostTheTtl` | `DEL` refused: the eviction error is counted, the stale read is observed, and the TTL ends it |

## Local setup

```bash
scripts/init-env.sh          # adds REDIS_PASSWORD to .env (generated, never printed)
docker compose up -d --wait redis
```

Services read `REDIS_HOST`, `REDIS_PORT` and `REDIS_PASSWORD`. The password is passed to
`redis-server` on its command line inside the container, so it is visible to `docker inspect`
on this machine. That is acceptable for a loopback-only development cache, but not for a
shared host.

## Production notes (not implemented here)

- Give rate limiting its own Redis instance with `noeviction`, so cache pressure can never evict
  rate-limit buckets. Locally, one instance with `volatile-lru` is shared.
- Use TLS and ACL users per client, not one shared password.
