# Next steps

Updated at the end of every milestone. Start a new session by reading this file and
`PROJECT_STATUS.md`, then run `git status`, `git log --oneline -5` and `git fetch` to compare
with `origin/main`.

## Immediately next: milestone 9, parts 2-3 (Keycloak, gateway)

Part 1 (notification worker) is done; see `docs/architecture/notification-worker.md`.

1. Keycloak: a versioned realm import under `deployment/keycloak/` (realm `commerceflow`, roles
   customer, catalog-admin, inventory-admin, operations-admin; a public client with PKCE for
   humans; a confidential client with client credentials for tests; audience `commerceflow-api`).
   Pin the image and add it to Compose.
2. Resource-server security for product and inventory admin routes (catalog-admin,
   inventory-admin), payment and notification admin routes (operations-admin), and internal
   routes (service identity or not exposed). Add negative tests. The end-to-end suite then uses
   role tokens for setup calls.
3. Gateway (Spring Cloud Gateway, server-webflux, release train 2025.1.5): routes for the catalog
   and order APIs only (no `/internal`, no `/admin` or actuator exposure by default), JWT
   validation, request ids, size limits, timeouts and error mapping.

## Known follow-ups

- Upgrade to Spring Boot 4.2.x and Spring Cloud 2026.0.x once springdoc supports it.
- Re-test google-java-format 1.37.0 with newer Spotless releases.
- Run the `Jenkinsfile` on a real Jenkins agent. Until then, report only local equivalents.
- Add a request-body size limit per service (Tomcat does not cap JSON bodies), together with
  the gateway limits in milestone 9.
- Consider keyset pagination for large catalogs. Offset paging is bounded by `max-page-number`.
- Purge expired idempotency records (retention P1D) with a bounded job.
