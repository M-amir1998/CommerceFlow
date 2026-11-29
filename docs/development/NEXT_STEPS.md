# Next steps

Updated at the end of every milestone. Start a new session by reading this file and
`PROJECT_STATUS.md`, then run `git status`, `git log --oneline -5` and `git fetch` to compare
with `origin/main`.

## Immediately next: milestone 6 (transactional outbox relay and idempotent consumers)

1. Outbox relay in order-service. Claim due rows with
   `SELECT ... FOR UPDATE SKIP LOCKED LIMIT n` and set a lease (`lease_until`) in a short
   transaction. Publish outside the transaction with spring-kafka (acks=all, idempotent) and
   wait for the ack. Then mark the row PUBLISHED in a new transaction, or record the attempt,
   next_attempt_at (exponential backoff with jitter) and last_error. After N attempts set FAILED
   (alert). Reclaim expired leases. Preserve per-aggregate order: publish only the oldest
   unpublished message per aggregate (or document and version-guard).
2. Metrics: outbox pending count and oldest age.
3. Inbox in inventory-service: an `inbox_message(consumer, event_id)` unique insert in the same
   transaction as the business change and its reply outbox row. A Kafka listener (manual ack
   after commit) for `inventory.commands` replies on `inventory.events` through inventory's own
   outbox and relay.
4. DLQ: classify `PoisonMessageException` as non-retryable and publish it to `<topic>.dlq` with
   safe headers; bounded retries for transient errors.
5. Tests: a crash after publish before mark (duplicate is absorbed), a crash before publish
   (recovered), broker down then up (backlog drains), duplicate delivery to the consumer (no
   second effect), poison message reaches the DLQ.

## Known follow-ups

- Upgrade to Spring Boot 4.2.x and Spring Cloud 2026.0.x once springdoc supports it.
- Re-test google-java-format 1.37.0 with newer Spotless releases.
- Run the `Jenkinsfile` on a real Jenkins agent. Until then, report only local equivalents.
- Add a request-body size limit per service (Tomcat does not cap JSON bodies), together with
  the gateway limits in milestone 9.
- Consider keyset pagination for large catalogs. Offset paging is bounded by `max-page-number`.
- Purge expired idempotency records (retention P1D) with a bounded job.

