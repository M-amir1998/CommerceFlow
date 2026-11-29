# Next steps

Updated at the end of every milestone. Start a new session by reading this file and
`PROJECT_STATUS.md`, then run `git status`, `git log --oneline -5` and `git fetch` to compare
with `origin/main`.

## Immediately next: milestone 11 (Compose stack and profiles)

Milestone 10 is complete (see `docs/architecture/caching.md`, `docs/architecture/resilience.md`
and `docs/benchmarks/cache-latency.md`).

1. One multi-stage Dockerfile pattern for the six Spring Boot services: Temurin 21 JRE base,
   pinned by digest, non-root user, layered jar, no build credentials. The JVM is container-aware
   (`MaxRAMPercentage`, explicit memory limits with headroom). Add a strict `.dockerignore`.
2. Compose profiles following the spec: `core` (business services, PostgreSQL, Kafka; tokens
   from Keycloak), `demo` (everything: gateway, Keycloak, Redis, notification worker) and
   `observe` (milestone 12). Health-checked startup with `depends_on: condition:
   service_healthy`, not sleeps. Only the gateway, and the infrastructure needed for
   development, are published, all on loopback.
3. A Kafka listener that works inside the Compose network and from the host.
4. `scripts/demo.sh` and `scripts/demo.ps1`: start the stack, create fixtures through the admin
   API, get a client-credentials token without printing it, place an order through the gateway,
   poll until it is terminal, and show stock, payment and notification state. They stop the
   stack only when asked.
5. `scripts/reset`: a dry run by default, and it deletes volumes only after explicit
   confirmation. It touches only `commerceflow_*` volumes, never others.
6. Run the real stack, record memory per container, and report anything unverified.

## Known follow-ups

- Upgrade to Spring Boot 4.2.x and Spring Cloud 2026.0.x once springdoc supports it.
- Re-test google-java-format 1.37.0 with newer Spotless releases.
- Run the `Jenkinsfile` on a real Jenkins agent. Until then, report only local equivalents.
- Add a request-body size limit per service (Tomcat does not cap JSON bodies). The gateway
  enforces 64 KB for public traffic, but the service ports are reachable directly.
- Consider keyset pagination for large catalogs. Offset paging is bounded by `max-page-number`.
- Purge expired idempotency records (retention P1D) with a bounded job.
