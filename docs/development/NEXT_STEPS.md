# Next steps

Updated at the end of every milestone. Start a new session by reading this file and
`PROJECT_STATUS.md`, then run `git status`, `git log --oneline -5` and `git fetch` to compare
with `origin/main`.

## Immediately next: milestone 6 part 2 (inbox consumers and DLQ)

Part 1 (outbox relay) is done. Next:

1. libs/messaging: `InboxStore.firstDelivery(consumer, eventId, now)`, using `INSERT ... ON
   CONFLICT DO NOTHING` in the caller's transaction. Add a consumer error handler: a bounded
   backoff (well under `max.poll.interval.ms`) that never retries `PoisonMessageException`;
   `DeadLetterPublishingRecoverer` to `<topic>.dlq` with partition -1, waiting for the send
   result, without the stack-trace header. Decide database-outage behaviour (do not dead-letter
   healthy commands: use longer backoff, then stop or pause).
2. inventory-service: V2 migration (outbox_message with seq, inbox_message), a Kafka listener on
   `inventory.commands` with manual ack after commit, and an application-level command handler
   that owns one retry plus one transaction around inbox, business change and reply outbox row.
   Expose the in-transaction bodies of `InventoryService`. Late commands (past deadline,
   validation) are answered with a rejection fact, never dead-lettered.
3. Tests: duplicate delivery (same event id) gives one effect; redelivery after a commit
   before the ack (fault hook) gives no double effect; a poison message reaches the DLQ; a reply
   fact is published.

## Known follow-ups

- Upgrade to Spring Boot 4.2.x and Spring Cloud 2026.0.x once springdoc supports it.
- Re-test google-java-format 1.37.0 with newer Spotless releases.
- Run the `Jenkinsfile` on a real Jenkins agent. Until then, report only local equivalents.
- Add a request-body size limit per service (Tomcat does not cap JSON bodies), together with
  the gateway limits in milestone 9.
- Consider keyset pagination for large catalogs. Offset paging is bounded by `max-page-number`.
- Purge expired idempotency records (retention P1D) with a bounded job.
