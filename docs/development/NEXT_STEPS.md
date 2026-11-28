# Next steps

Updated at the end of every milestone. Start a new session by reading this file and
`PROJECT_STATUS.md`, then run `git status`, `git log --oneline -5` and `git fetch` to compare
with `origin/main`.

## Immediately next: milestone 3 part 2 (reservation lifecycle and expiry)

1. Done: query-plan study (`docs/benchmarks/catalog-query-plans.md`). Follow-up: decide whether
   the catalog list should drop the exact `count(*)` (about 14 ms per request at 180k rows).
2. Done in part 1: create the `services/inventory-service` module with its own `inventory` database
   (add it to `deployment/compose/postgres/init/01-create-service-databases.sh` and `.env.example`).
   - Write migrations for `stock_item(sku, on_hand, reserved, version)` with
     `CHECK (reserved >= 0 AND on_hand >= reserved)`, plus `reservation` and `reservation_line`
     with a unique business key `(order_id)`.
   - Make reservations atomic and all-or-nothing across lines: sort SKUs, then run a guarded
     `UPDATE ... SET reserved = reserved + :q WHERE sku = :sku AND on_hand - reserved >= :q` and
     roll back the whole transaction if any line fails.
   - Add commit, release and reversal, each with state guards, and an idempotent operation key.
   - Add an expiry worker with an injected clock, bounded batches and `FOR UPDATE SKIP LOCKED`.
   - Concurrency ITs: oversell race on one SKU, reverse-order multi-SKU deadlock check, duplicate
     commands, commit vs expiry.
   - Add an isolated test-only "unsafe read-then-write" baseline that demonstrates the oversell.
     It must never be wired into the application.
3. Part 2 (next): commit, release and reverse with state guards. Treat the deadline as
   clock-based: a late commit expires the reservation and returns EXPIRED. Release of an
   unknown order writes a tombstone. Add the expiry worker (one reservation per transaction,
   FOR UPDATE SKIP LOCKED, scheduled trigger off in ITs).
   - Tests: commit vs expiry race, release vs commit race, duplicates of each command, a
     transition table unit test, a late reserve after release, and replay after a crash
     between commit and reply.

## Known follow-ups

- Upgrade to Spring Boot 4.2.x and Spring Cloud 2026.0.x once springdoc supports it.
- Re-test google-java-format 1.37.0 with newer Spotless releases.
- Run the `Jenkinsfile` on a real Jenkins agent. Until then, report only local equivalents.
- Add a request-body size limit per service (Tomcat does not cap JSON bodies), together with
  the gateway limits in milestone 9.
- Consider keyset pagination for large catalogs. Offset paging is bounded by `max-page-number`.
