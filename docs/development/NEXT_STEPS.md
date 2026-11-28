# Next steps

Updated at the end of every milestone. Start a new session by reading this file and
`PROJECT_STATUS.md`, then run `git status`, `git log --oneline -5` and `git fetch` to compare
with `origin/main`.

## Immediately next: milestone 2 (catalog and PostgreSQL)

1. Docker: the daemon was not running on 2026-11-28 (Docker Desktop is installed). Check free RAM,
   then start Docker Desktop with a bounded wait. If it asks for a WSL install or update,
   elevation or sign-in, stop and mark integration tests BLOCKED.
2. Add JPA, Flyway and PostgreSQL to `product-service`. Write migration `V1__create_product.sql`
   (UUID id, unique SKU, `price_minor BIGINT CHECK (price_minor > 0)`, `currency CHAR(3)`,
   status, version, timestamps, indexes for list and filter queries).
3. Add a persistence adapter (separate JPA entity mapped to `domain.Product`) and an application
   service with `@Transactional` use cases and an injected `Clock`.
4. Add an HTTP API: `POST/PUT/GET /api/v1/products`, deactivate, bounded pagination, filter and
   sort allowlist, RFC 9457 problem details, `If-Match` and version for optimistic locking.
5. Use springdoc 3.2.x for the OpenAPI document. Check compatibility on first build.
6. Write Testcontainers ITs: migrations, constraints, optimistic-lock conflict and pagination.
7. Add synthetic seed data and `EXPLAIN (ANALYZE, BUFFERS)` evidence, in a separate commit.

## Known follow-ups

- Upgrade to Spring Boot 4.2.x and Spring Cloud 2026.0.x once springdoc supports it.
- Re-test google-java-format 1.37.0 with newer Spotless releases.
- Run the `Jenkinsfile` on a real Jenkins agent. Until then, report only local equivalents.
