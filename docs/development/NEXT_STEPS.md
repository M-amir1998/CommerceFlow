# Next steps

Updated at the end of every milestone. Start a new session by reading this file and
`PROJECT_STATUS.md`, then run `git status`, `git log --oneline -5` and `git fetch` to compare
with `origin/main`.

## Immediately next: milestone 9, part 3 (gateway)

Parts 1-2 are done: the notification worker, and Keycloak with OIDC in every service (see
`docs/architecture/security.md`).

1. `services/api-gateway`: Spring Cloud Gateway (server-webflux, release train 2025.1.5).
   - Routes only for the catalog (`/api/v1/products/**`) and order (`/api/v1/orders/**`) APIs. No
     `/internal`, `/admin` or actuator exposure by default.
   - JWT validation as an early check (the services still validate).
   - A request id (`X-Request-Id`): generated if absent, a bounded format if present, echoed
     back and forwarded.
   - Request size limits, connect and response timeouts, and RFC 9457 error mapping for
     upstream failures.
2. Tests: route allowlist, rejection of `/internal` and `/admin`, size limit, timeout mapping,
   request-id propagation, and tokens checked at the edge. Add the gateway to the end-to-end
   platform and drive one checkout through it.

## Known follow-ups

- Upgrade to Spring Boot 4.2.x and Spring Cloud 2026.0.x once springdoc supports it.
- Re-test google-java-format 1.37.0 with newer Spotless releases.
- Run the `Jenkinsfile` on a real Jenkins agent. Until then, report only local equivalents.
- Add a request-body size limit per service (Tomcat does not cap JSON bodies), together with
  the gateway limits in milestone 9.
- Consider keyset pagination for large catalogs. Offset paging is bounded by `max-page-number`.
- Purge expired idempotency records (retention P1D) with a bounded job.
