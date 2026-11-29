# Next steps

Updated at the end of every milestone. Start a new session by reading this file and
`PROJECT_STATUS.md`, then run `git status`, `git log --oneline -5` and `git fetch` to compare
with `origin/main`.

## Immediately next

All 16 milestones are complete and `v0.1.0` is tagged (a local development release). The
highest-value next steps, in order:

1. Run the `Jenkinsfile` on a real Jenkins agent and record the result.
2. Verify NetworkPolicy enforcement on a CNI with working nftables.
3. Raise completion throughput in order-service (the load report's finding 4), then rerun the
   load studies against the SLOs.

## Known follow-ups

- Upgrade to Spring Boot 4.2.x and Spring Cloud 2026.0.x once springdoc supports it.
- Re-test google-java-format 1.37.0 with newer Spotless releases.
- Completion throughput is CPU-bound in order-service (one CPU) and far below acceptance under
  load; consider a shorter relay poll or a wake-up after commit, more CPU or replicas, and
  gateway admission control at the completion rate (docs/benchmarks/checkout-load.md).
- Kafka consumer failover takes up to the 45 s session timeout after a crash (measured in
  the drills). Evaluate static membership (`group.instance.id` per replica) or a shorter
  `session.timeout.ms`.
- Find why `docker compose up` from different shells recreates the bind-mounted services
  on Windows (see local-stack.md); consider a Keycloak volume so keys survive recreation.
- Run the `Jenkinsfile` on a real Jenkins agent. Until then, report only local equivalents.
- Verify NetworkPolicy enforcement on a CNI with working nftables (a Linux host, Calico or Cilium).
- Docker Desktop's VM uses cgroup v1: Kubernetes 1.35+ kind nodes do not start there.
- A cold burst of concurrent checkouts can be refused with 503 at first: the catalog lookup
  times out while product-service warms up, the circuit breaker opens, and the bulkhead
  (16) sheds the rest. Clients must retry with the same Idempotency-Key (the showcase does;
  its first cold run accepted 0 of 20, a later one 3 of 20 while the breaker was half-open).
  Consider a catalog warm-up before readiness, or Retry-After on these 503s.
- Add a request-body size limit per service (Tomcat does not cap JSON bodies). The gateway
  enforces 64 KB for public traffic, but the service ports are reachable directly.
- Consider keyset pagination for large catalogs. Offset paging is bounded by `max-page-number`.
- Purge expired idempotency records (retention P1D) with a bounded job.
