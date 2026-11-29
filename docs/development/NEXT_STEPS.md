# Next steps

Updated at the end of every milestone. Start a new session by reading this file and
`PROJECT_STATUS.md`, then run `git status`, `git log --oneline -5` and `git fetch` to compare
with `origin/main`.

## Immediately next: milestone 8 part 3 (cross-service end-to-end run)

1. Create an `integration-tests` Maven module, last in the reactor. Its JUnit tests start
   PostgreSQL (all service databases, using the init script), Kafka plus topics, and a test-only
   OIDC issuer (WireMock JWKS with an RSA key generated per run). They then launch the product,
   inventory, order and payment jars as processes, with capped heaps and random ports.
2. Scenarios (assert through HTTP and test-only database checks):
   - the happy path reaches CONFIRMED with stock deducted, one capture and one ledger entry;
   - insufficient stock gives FAILED;
   - a decline (amount ...401) gives FAILED with stock released;
   - a capture rejection (...402) gives FAILED with stock reversed and the payment voided;
   - an unconfirmable authorization (...505) gives MANUAL_REVIEW;
   - a duplicate POST gives one order;
   - customer B cannot read A's order.
3. Stop the Compose stack before running (RAM).

## Known follow-ups

- Upgrade to Spring Boot 4.2.x and Spring Cloud 2026.0.x once springdoc supports it.
- Re-test google-java-format 1.37.0 with newer Spotless releases.
- Run the `Jenkinsfile` on a real Jenkins agent. Until then, report only local equivalents.
- Add a request-body size limit per service (Tomcat does not cap JSON bodies), together with
  the gateway limits in milestone 9.
- Consider keyset pagination for large catalogs. Offset paging is bounded by `max-page-number`.
- Purge expired idempotency records (retention P1D) with a bounded job.
