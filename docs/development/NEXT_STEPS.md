# Next steps

Updated at the end of every milestone. Start a new session by reading this file and
`PROJECT_STATUS.md`, then run `git status`, `git log --oneline -5` and `git fetch` to compare
with `origin/main`.

## Immediately next: milestone 4 (order domain and API)

Milestones 1-3 are done. The order service is next:

1. Create the `services/order-service` module, with an `orders` database added to the init script,
   `.env.example` and compose.yaml, then run `scripts/provision-databases.sh`.
2. Domain: `Order` aggregate, `OrderLine` with frozen unit price and catalog version, server-
   computed total in one currency, explicit state enum (PENDING ... CONFIRMED / FAILED /
   COMPENSATING / MANUAL_REVIEW), and a transition guard table with unit tests.
3. Idempotency: an `idempotency_key` table with a unique `(customer_id, key)` and a SHA-256
   canonical request hash. The same key and body returns the same order; the same key with a
   different body is 409. Write the key, the order and the initial outbox row in one transaction.
   On a unique violation, read the winner in a fresh transaction.
4. API: `POST /api/v1/orders` (202 + Location), `GET /api/v1/orders/{id}`, and
   `GET /api/v1/orders` with keyset pagination. Until milestone 9 the customer comes from a
   clearly labelled test-only header.
5. Price lookup through a port with a fake in tests (the product-service HTTP client comes with a
   timeout).
6. Tests: concurrent identical requests produce one order; a different body is 409; validation.

## Known follow-ups

- Upgrade to Spring Boot 4.2.x and Spring Cloud 2026.0.x once springdoc supports it.
- Re-test google-java-format 1.37.0 with newer Spotless releases.
- Run the `Jenkinsfile` on a real Jenkins agent. Until then, report only local equivalents.
- Add a request-body size limit per service (Tomcat does not cap JSON bodies), together with
  the gateway limits in milestone 9.
- Consider keyset pagination for large catalogs. Offset paging is bounded by `max-page-number`.
