# Next steps

Updated at the end of every milestone. Start a new session by reading this file and
`PROJECT_STATUS.md`, then run `git status`, `git log --oneline -5` and `git fetch` to compare
with `origin/main`.

## Immediately next: milestone 15 (Kubernetes and Jenkins hardening)

Milestone 14 is complete (see `docs/benchmarks/checkout-load.md`). Already written and
schema-validated, not yet committed: the Helm chart (`deployment/helm`), the kind scripts
(`deployment/k8s-local`), the hardened `Jenkinsfile` and `scripts/ci-local.sh`.

1. Run `scripts/ci-local.sh` end to end: secret scan, Trivy jar and image scans, SBOM. Triage
   every HIGH and CRITICAL finding (fix, or accept in `.trivyignore` with a reason).
2. Deploy to kind with `deployment/k8s-local/up.sh` (Compose stopped first) and run the demo
   through the chart. Record pods, memory and the result.
3. Commit `feat(deployment): add Helm-based deployment` and `ci: enforce backend quality and
   security gates` separately.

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
- Add a request-body size limit per service (Tomcat does not cap JSON bodies). The gateway
  enforces 64 KB for public traffic, but the service ports are reachable directly.
- Consider keyset pagination for large catalogs. Offset paging is bounded by `max-page-number`.
- Purge expired idempotency records (retention P1D) with a bounded job.
