# Next steps

Updated at the end of every milestone. Start a new session by reading this file and
`PROJECT_STATUS.md`, then run `git status`, `git log --oneline -5` and `git fetch` to compare
with `origin/main`.

## Immediately next: milestone 14 (benchmarks)

Milestone 13 is complete (see `docs/reliability/failure-drills.md`).

1. k6 scripts (pinned k6 image, run in Docker against the Compose stack through the gateway):
   catalog browse, checkout (token per virtual user from Keycloak client credentials; no
   secrets printed), and a mixed workload. Stated synthetic data, warm-up, duration and
   arrival rates.
2. Measure the SLIs from `docs/observability/slo.md`: acceptance latency (p50, p95, p99), outcome
   time to a terminal state, error rates (infrastructure separated from business outcomes),
   throughput, and resource use (from Prometheus during the run).
3. Experiments, each with a stated hypothesis: outbox poll interval (0.5 s vs 0.1 s) against
   outcome latency (the traces show it dominates); cache on and off for catalog reads; rate-limit
   behavior at overload (429s instead of collapse).
4. Report every number with its run id, the command, the machine, and missed targets marked as
   missed. Plots are generated from the raw k6 and Prometheus output.

## Known follow-ups

- Upgrade to Spring Boot 4.2.x and Spring Cloud 2026.0.x once springdoc supports it.
- Re-test google-java-format 1.37.0 with newer Spotless releases.
- Kafka consumer failover takes up to the 45 s session timeout after a crash (measured in
  the drills). Evaluate static membership (`group.instance.id` per replica) or a shorter
  `session.timeout.ms`.
- Find why `docker compose up` from different shells recreates the bind-mounted services
  on Windows (see local-stack.md); consider a Keycloak volume so keys survive recreation.
- Run the `Jenkinsfile` on a real Jenkins agent. Until then, report only local equivalents.
- Add a request-body size limit per service (Tomcat does not cap JSON bodies). The gateway
  enforces 64 KB for public traffic, but the service ports are reachable directly.
- Consider keyset pagination for large catalogs. Offset paging is bounded by `max-page-number`.
- Purge expired idempotency records (retention P1D) with a bounded job.
