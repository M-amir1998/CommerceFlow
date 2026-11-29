# Next steps

Updated at the end of every milestone. Start a new session by reading this file and
`PROJECT_STATUS.md`, then run `git status`, `git log --oneline -5` and `git fetch` to compare
with `origin/main`.

## Immediately next: milestone 12 (observability)

Milestone 11 is complete (see `docs/development/local-stack.md`).

1. Metrics: Prometheus registry and endpoint in every service, with bounded labels only (no order
   ids, customer ids or raw paths). Add the missing business metrics: oldest outbox message age,
   saga instances per state and the oldest non-terminal age, order outcomes, reservation
   expirations, payment declines, reconciliation backlog, and dead-lettered messages.
2. Tracing: Micrometer Tracing with an OpenTelemetry bridge and an OTLP exporter. HTTP is traced
   automatically. For Kafka, store a validated W3C `traceparent` in the outbox row (an additive
   migration), set it as a header on publish, and let the consumer observation continue the
   trace. Never trust baggage.
3. Structured JSON logs (`logging.structured.format.console`) with trace and span ids. No
   secrets, tokens or payloads.
4. `observe` Compose profile: Prometheus, Grafana (provisioned dashboards: API RED, checkout
   funnel, saga and backlogs, inventory and payments, JVM and pools), and Jaeger receiving OTLP,
   all with limited retention and loopback ports.
5. Alert rules (stuck orders, outbox age, DLQ growth, error rate, consumer backlog) with stated
   demo thresholds, runbooks and an SLO document.
6. Capture a real trace for one confirmed and one compensated checkout, plus a dashboard
   screenshot from a real run.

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
