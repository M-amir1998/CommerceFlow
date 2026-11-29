# Product read cache: latency and throughput, with and without Redis

A measured comparison of three ways product-service answers a single-product read with the same
JSON body. See [caching.md](../architecture/caching.md) for the design.

> Two runs on one developer laptop with synthetic data, client and server on the same machine.
> These numbers show **relative** behaviour of the three paths on this machine. They are not
> capacity figures and must not be read as production latency.

## How to reproduce

```bash
./mvnw -q install -DskipTests
./mvnw -Pintegration -pl services/product-service verify -Dit.test=CacheLatencyMeasurement
# results: services/product-service/target/measurements/cache-latency-<run id>.md
```

`CacheLatencyMeasurement` is excluded from normal builds: its name matches neither `*Test` nor
`*IT`.

## Method

| | |
|---|---|
| Server | product-service in-process (`@SpringBootTest`, random port), Tomcat, Hikari pool 5 |
| Data | PostgreSQL 18.7 and Redis 8.12 in Testcontainers on Docker Desktop (WSL2 kernel 5.15, 12 CPUs, 7.6 GiB VM) |
| Client | JDK `HttpClient` on loopback, timing each request client-side (send to full body) |
| Data set | 1000 products; reads cycle over the first 200 |
| Warm-up | 1000 requests per path before timing |
| Sequential | 3000 timed requests per path, one client |
| Concurrent | 6000 requests per path over 8 client threads |
| Machine | Windows 11 Pro, 12 logical CPUs, 15.6 GiB RAM, Temurin 21.0.13.1+2 |

The three paths:

| Path | Work per request |
|---|---|
| PostgreSQL only | `GET /api/v1/products/by-sku/{sku}`: unique-index lookup. This path never uses the cache, so it is the baseline. |
| Cache miss | `GET /api/v1/products/{id}` after deleting its key (the delete is not timed): Redis GET, primary-key lookup, Redis SET |
| Cache hit | `GET /api/v1/products/{id}` with the entry present: Redis GET only. The run asserts that every timed read was counted as a hit. |

The baseline uses the SKU index and the cached path the primary key. Both are single-row B-tree
lookups on a 1000-row table, so the difference between them is negligible next to the network
round trip. The baseline is used because it is the same service and response, with the cache
out of the path.

## Results

Sequential latency in milliseconds:

| Path | Run | p50 | p95 | p99 | mean | max |
|---|---|---|---|---|---|---|
| PostgreSQL only | 20261129T115122Z | 3.01 | 5.30 | 6.83 | 3.30 | 13.05 |
| | 20261129T115303Z | 2.99 | 5.35 | 6.89 | 3.29 | 16.56 |
| Cache miss | 20261129T115122Z | 4.09 | 8.01 | 10.63 | 4.65 | 18.62 |
| | 20261129T115303Z | 4.00 | 7.70 | 9.75 | 4.49 | 14.28 |
| Cache hit | 20261129T115122Z | 1.25 | 2.99 | 4.25 | 1.58 | 25.71 |
| | 20261129T115303Z | 1.29 | 2.75 | 3.79 | 1.55 | 11.54 |

Throughput, 8 client threads:

| Path | Run | requests/s |
|---|---|---|
| PostgreSQL only | 20261129T115122Z | 1102 |
| | 20261129T115303Z | 1103 |
| Cache hit | 20261129T115122Z | 3420 |
| | 20261129T115303Z | 3125 |

## Reading the numbers

- **A hit is about 2.3x faster at p50** (1.3 ms vs 3.0 ms) and **about 3x the throughput** under
  8 concurrent clients. Throughput on the database path is also bounded by the deliberate 5-connection pool.
- **A miss costs about 1 ms more than no cache at all** (two extra Redis round trips). The cache
  only pays off when entries are read several times within their TTL. With a 30 s TTL and a
  read-mostly catalog that is the expected case, but a cold or write-heavy catalog would be
  slower with the cache.
- **Variance**: the two runs agree within a few percent on p50 and p95. Max values swing (11.5 to
  25.7 ms for hits) because of GC and Docker Desktop scheduling, so no conclusion is drawn from
  them.
- **What this does not show**: network distances in a real deployment (Redis and PostgreSQL on
  other hosts), larger data sets that do not fit PostgreSQL's buffers, or behaviour under
  overload. The k6 load tests (milestone 14) cover the HTTP path through the gateway.
