# Next steps

Updated at the end of every milestone. Start a new session by reading this file and
`PROJECT_STATUS.md`, then run `git status`, `git log --oneline -5` and `git fetch` to compare
with `origin/main`.

## Immediately next: milestone 16 (docs, visual assets and release gate)

Milestone 15 is complete (Helm deployed on kind; CI gates pass locally). Remaining:

1. The README rewritten around the real evidence, with a demo animation rendered from a real
   transcript (`Demo.java showcase`, `docs/assets/render_demo_gif.py`).
2. Tutorials, interview guide, runbooks and ADRs 0010 to 0013 (written; to be committed).
3. Release gate: a clean build with every test, scans, the demo, and a final git review. Tag
   `v0.1.0` only if every gate passes, and record why if not.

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
- Add a request-body size limit per service (Tomcat does not cap JSON bodies). The gateway
  enforces 64 KB for public traffic, but the service ports are reachable directly.
- Consider keyset pagination for large catalogs. Offset paging is bounded by `max-page-number`.
- Purge expired idempotency records (retention P1D) with a bounded job.
