# Resilience: bounds, timeouts, breakers and degraded behavior

Every queue, pool and wait in the system has an explicit upper bound, and every dependency
failure has a declared behavior. Nothing waits forever. No failure produces a fabricated
success, such as an order that was never stored or a price that was never checked.

## Dependency failure matrix

| Dependency down or slow | Behavior | Client sees | Evidence |
|---|---|---|---|
| Catalog, during order placement | Bulkhead (16 concurrent lookups) and circuit breaker, no retry. No order is stored | 503 `CATALOG_UNAVAILABLE` with `Retry-After` (the breaker's open period when it is open, else 1 s); retry with the same Idempotency-Key | `ResilientCatalogPortTest` (4), `HttpCatalogClientTest`, `OrderApiIT` |
| Redis, for the product cache | Fail open to PostgreSQL. The circuit breaker skips Redis after repeated failures | Correct data, slightly slower | `ProductCacheIT` |
| Redis, for gateway order writes | Fail closed | 503 problem+json, `Retry-After: 1` | `RateLimitIT.whenRedisIsDownOrderWritesFailClosedAndReadsFailOpen` |
| Redis, for gateway reads | Fail open, counted as `degraded_allowed` | Normal answer, unlimited for the outage | same |
| Upstream service, behind the gateway | Connect timeout 2 s, response timeout 10 s, bounded pool | 503 (unreachable), 504 (timeout), 502 (reset) | `GatewayIT` |
| Kafka, PostgreSQL or a consumer | Outbox, inbox, retries with backoff, DLQ, saga deadlines (milestones 6 to 8) | Order stays pending, then fails or goes to review; never a false CONFIRMED | `CheckoutEndToEndIT`, [checkout-saga.md](checkout-saga.md) |

## Bounds per process

| Process | Bound | Value | Behavior when reached |
|---|---|---|---|
| api-gateway | Upstream connection pool | FIXED, 200 connections, 2 s acquire timeout | Request fails as 504 |
| | Request body / headers | 64 KB / 16 KB | Refused before any upstream call (413 for bodies, tested) |
| | Rate limits (token buckets in Redis) | catalog-read 60 burst, 30/s per client address; order-read 60, 20/s per subject; order-write 10, 1/s per subject | 429 with `Retry-After` |
| | Redis deadline | 500 ms (was 200 ms; raised after the load test) | Per-policy fail-open or fail-closed |
| HTTP services (Tomcat) | Worker threads | 50 (`SERVER_MAX_THREADS`) | Further requests wait in accept-count |
| | Accept queue / connections | 50 / 500 | Connection refused beyond them |
| | Request body for forms / swallowed upload | 64 KB | Rejected |
| | Database pool (Hikari) | 5 connections, 3 s wait | The request fails after 3 s instead of queueing forever |
| | SQL guards | `statement_timeout` 5 s, `lock_timeout` 2 s, `idle_in_transaction_session_timeout` 10 s | Statement aborted, transaction rolled back |
| order-service | Catalog lookup | connect 1 s, read 2 s, bulkhead 16, breaker (20-call window, 50% failures, at least 10 calls, open 15 s) | 503 `CATALOG_UNAVAILABLE`, `Retry-After` |
| product-service | Redis | 250 ms command and connect timeout, breaker (20-call window, 50%, at least 5, open 10 s) | Read from PostgreSQL |
| Kafka consumers (all) | Concurrency / poll size | 1 consumer thread, `max.poll.records` 50 | Back-pressure: Kafka keeps the backlog |
| Outbox relays | Batch / lease / send deadline | 100 rows / 60 s / 20 s | The next poll retries with backoff |
| Workers (expiry, reconciliation, delivery) | Batch per run | 100 / 50 / 50 | The rest waits for the next run |
| Schedulers | Threads | Spring's single scheduler thread per service | A slow job delays the next, never piles up |

A 50-thread Tomcat in front of a 5-connection pool looks lopsided, but it is deliberate. Most
requests hold a connection for milliseconds, and threads waiting for one give up after 3 s. A
larger pool would move the queue into PostgreSQL, whose `max_connections` (60 locally) is shared
by all five services.

## Circuit breakers

Both breakers use the Resilience4j core API directly: no annotations, no AOP proxies. Each is
built once in a configuration class and wraps exactly one call site, which makes it easy to
find and to test.

| Breaker | Where | Counts as failure | Open state | Metrics |
|---|---|---|---|---|
| `catalog` | order-service, `ResilientCatalogPort` | Any `CatalogUnavailableException` (timeout, refused, 5xx, unreadable body) | Fail fast with 503 for 15 s, then 3 trial calls | `resilience4j.circuitbreaker.state{name=catalog}`, `resilience4j.bulkhead.available.concurrent.calls{name=catalog}` |
| `catalog-cache` | product-service, `RedisProductCache` | Any Redis exception or timeout | Skip Redis for 10 s, then 2 trial calls | `resilience4j.circuitbreaker.state{name=catalog-cache}`, `catalog.cache.requests` |

Transitions are logged at WARN, for example `Catalog circuit breaker: State transition from
CLOSED to OPEN`. The bulkhead sits outside the breaker, so a rejected call (too many concurrent
lookups) never counts as a catalog failure. A test asserts this.

## Retries

| Call | Retried? | Why |
|---|---|---|
| Catalog lookup (order-service) | No | The client's POST is retryable with its Idempotency-Key. A retry inside the request would multiply load on a struggling catalog, and its time would come out of the same request deadline. |
| Gateway to upstream | No | `POST /orders` must never be replayed by the edge. GET retries would double load during exactly the incidents they are meant to hide. |
| Kafka publish (outbox relay) | Yes, with backoff | The publish is idempotent at the consumer (inbox) and the outbox row is durable. |
| Consumer processing (all services, `ConsumerErrorHandling`) | Database outage: every 5 s until it is back (the partition waits). Unexpected errors: 3 quick retries with exponential backoff, then DLQ. Poison: DLQ at once, no retry | A healthy command must never be dead-lettered just because PostgreSQL was briefly down. |
| Inventory lock conflicts | Up to 3 attempts inside the service, then 503 `CONTENTION` | Short lock waits on hot SKUs. |
| Payment reconciliation | Yes, with backoff, escalated to review after 5 attempts | An unknown provider outcome must be resolved, never guessed. |

## Evidence summary

| Test | Count |
|---|---|
| `ResilientCatalogPortTest`: breaker opens and stops calling (0 extra requests while open), closes after recovery with the transitions recorded, bulkhead rejects in under 200 ms without reaching the catalog or tripping the breaker | 3 |
| `RateLimitIT` (real Redis): limits and refill, per-subject and per-address buckets, keys hashed and expiring, two replicas sharing one bucket under 40 concurrent attempts (exactly 10 granted), Redis down: writes 503, reads allowed | 5 |
| `ProductCacheIT` (real Redis and PostgreSQL) | 5 |
| `GatewayIT` | 7 |
| Measured cache vs database latency | [cache-latency.md](../benchmarks/cache-latency.md) |
