# Next steps

Updated at the end of every milestone. Start a new session by reading this file and
`PROJECT_STATUS.md`, then run `git status`, `git log --oneline -5` and `git fetch` to compare
with `origin/main`.

## Immediately next: milestone 9 (notifications, Keycloak, gateway)

1. `services/notification-worker`: consumes `order.events` (OrderConfirmed, OrderFailed,
   OrderNeedsReview), keeps a `notification` table with a unique constraint on the business
   notification id, uses a local fake sink (a log line or a table with a synthetic address
   derived from the customer ref), and has its own inbox, retries and DLQ. A failing sink never
   affects orders.
2. Keycloak: a versioned realm import under `deployment/keycloak/` (realm `commerceflow`, roles
   customer, catalog-admin, inventory-admin, operations-admin; a public client with PKCE for
   humans; a confidential client with client credentials for tests; audience `commerceflow-api`).
   Pin the image and add it to Compose.
3. Resource-server security for product and inventory admin routes (catalog-admin,
   inventory-admin), and for internal routes (service identity or not exposed). Add negative
   tests.
4. Gateway (Spring Cloud Gateway, server-webflux, release train 2025.1.5): routes for the catalog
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
