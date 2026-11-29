# Next steps

Updated at the end of every milestone. Start a new session by reading this file and
`PROJECT_STATUS.md`, then run `git status`, `git log --oneline -5` and `git fetch` to compare
with `origin/main`.

## Immediately next: milestone 13 (failure drills and acceptance)

Milestone 12 is complete (see `docs/observability/`).

1. An acceptance suite (integration-tests, real processes) with one scenario per spec item:
   duplicate command and result, stale and out-of-order event, Kafka down then back, inventory
   service killed and restarted, database outage, Redis down, slow payment, declined payment,
   ambiguous provider timeout, worker crash and restart, saga deadline, insufficient stock,
   concurrent oversell attempt.
2. At least one real kill and restart (the process, not a mocked exception), with the durable
   state checked afterwards through the APIs and test-only database reads.
3. For each scenario: invariants stated before (no duplicate charge, no oversell, stock
   conservation), the state measured after recovery, recovery time and duplicate count.
   Safety and liveness are reported separately.
4. An audited DLQ redrive tool: a dry run by default, an explicit message selection, an audit
   record per redriven message, and redrive through the normal consumer path (inbox
   deduplication still applies).
5. Trigger at least one alert on the observe stack during a drill (for example `StuckOrders`
   while payment-service is stopped) and record it.

## Known follow-ups

- Upgrade to Spring Boot 4.2.x and Spring Cloud 2026.0.x once springdoc supports it.
- Re-test google-java-format 1.37.0 with newer Spotless releases.
- Find why `docker compose up` from different shells recreates the bind-mounted services
  on Windows (see local-stack.md); consider a Keycloak volume so keys survive recreation.
- Run the `Jenkinsfile` on a real Jenkins agent. Until then, report only local equivalents.
- Add a request-body size limit per service (Tomcat does not cap JSON bodies). The gateway
  enforces 64 KB for public traffic, but the service ports are reachable directly.
- Consider keyset pagination for large catalogs. Offset paging is bounded by `max-page-number`.
- Purge expired idempotency records (retention P1D) with a bounded job.
