# Next steps

Updated at the end of every milestone. Start a new session by reading this file and
`PROJECT_STATUS.md`, then run `git status`, `git log --oneline -5` and `git fetch` to compare
with `origin/main`.

## Immediately next: milestone 5 (event contracts and Kafka)

1. Check the Apache Kafka KRaft image (`apache/kafka`): pin a tag and digest, add it to compose.yaml
   (single broker, loopback listener for host tests, internal listener for containers, small
   retention, memory limit).
2. Create a `contracts/events` Maven module with immutable envelope and payload records only
   (eventId, eventType, schemaVersion, occurredAt, producer, aggregateType, aggregateId,
   aggregateVersion, correlationId, causationId, payload), JSON Schemas under
   `contracts/events/schemas`, and example messages under `contracts/examples`.
3. Topics: `inventory.commands`, `inventory.events`, `payment.commands`, `payment.events`,
   `order.events`. Key is the order id (ordering is per partition only).
4. Contract tests: examples validate against the schemas; additive (backward-compatible)
   evolution; unknown major versions are rejected; no Java native serialization and no
   type-info deserialization.
5. A real-broker smoke test with Testcontainers Kafka: produce an envelope and consume it, with
   the correlation id preserved in headers.

## Known follow-ups

- Upgrade to Spring Boot 4.2.x and Spring Cloud 2026.0.x once springdoc supports it.
- Re-test google-java-format 1.37.0 with newer Spotless releases.
- Run the `Jenkinsfile` on a real Jenkins agent. Until then, report only local equivalents.
- Add a request-body size limit per service (Tomcat does not cap JSON bodies), together with
  the gateway limits in milestone 9.
- Consider keyset pagination for large catalogs. Offset paging is bounded by `max-page-number`.
- Purge expired idempotency records (retention P1D) with a bounded job.
- Order events currently carry a provisional `OrderPlaced` v1 payload; align it with the
  milestone 5 contracts before anything consumes it.
