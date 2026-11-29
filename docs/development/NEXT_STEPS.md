# Next steps

Updated at the end of every milestone. Start a new session by reading this file and
`PROJECT_STATUS.md`, then run `git status`, `git log --oneline -5` and `git fetch` to compare
with `origin/main`.

## Immediately next: milestone 10 (Redis and resilience)

Milestone 9 is complete: the notification worker, Keycloak with OIDC in every service, and the
API gateway (see `docs/architecture/gateway.md`).

1. **Product read cache** (product-service): cache-aside in Redis for `GET /api/v1/products/{id}`
   only, with namespaced and versioned keys, a TTL, eviction after commit and a circuit breaker.
   On Redis failure, reads go to PostgreSQL. The price lookup used by the order service never
   reads the cache. Tests cover staleness after a failed eviction and outage behavior.
2. **Gateway rate limiting**: a Redis token bucket (Lua, atomic), keyed by token subject for
   order writes and by client address for catalog reads. Order writes fail closed (503) when
   Redis is unavailable; catalog reads fail open, with a counter. Responses are 429
   problem+json with `Retry-After`.
3. **Order service to catalog**: a Resilience4j circuit breaker and bulkhead around the price
   lookup, with observable state transitions. Still no retries (see `HttpCatalogClient`). The
   503 response creates no order.
4. Explicit bounds in every service (Tomcat threads, pools, consumer concurrency), documented in
   one table.
5. A measured baseline vs cache comparison (synthetic, local, with the method stated).

## Known follow-ups

- Upgrade to Spring Boot 4.2.x and Spring Cloud 2026.0.x once springdoc supports it.
- Re-test google-java-format 1.37.0 with newer Spotless releases.
- Run the `Jenkinsfile` on a real Jenkins agent. Until then, report only local equivalents.
- Add a request-body size limit per service (Tomcat does not cap JSON bodies). The gateway
  enforces 64 KB for public traffic, but the service ports are reachable directly.
- Consider keyset pagination for large catalogs. Offset paging is bounded by `max-page-number`.
- Purge expired idempotency records (retention P1D) with a bounded job.
