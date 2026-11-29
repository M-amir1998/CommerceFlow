# Next steps

Updated at the end of every milestone. Start a new session by reading this file and
`PROJECT_STATUS.md`, then run `git status`, `git log --oneline -5` and `git fetch` to compare
with `origin/main`.

## Immediately next: milestone 8 (checkout saga)

1. order-service consumes `inventory.events` and `payment.events` (inbox), with saga state on
   the order: current step, pending command, operation ids (authorization, capture, void,
   refund), deadline and retry count.
2. Happy path: OrderPlaced, then ReserveInventory (RESERVING), then on InventoryReserved
   AuthorizePayment (AUTHORIZING), then on PaymentAuthorized CommitInventory (COMMITTING_STOCK),
   then on InventoryCommitted CapturePayment (CAPTURING), then on PaymentCaptured CONFIRMED and
   OrderConfirmed.
3. Compensation: a reservation rejection leads to FAILED. A decline leads to ReleaseInventory,
   then COMPENSATING, then FAILED. A commit rejection (expired) leads to VoidPayment, then FAILED.
   A capture failure leads to ReverseInventory plus VoidPayment, then FAILED. PaymentOutcomeUnknown
   leads to MANUAL_REVIEW.
4. Guard every event against the state table and the expected operation id. Ignore stale or
   duplicate events (logged and counted). One transaction covers the inbox insert, the order
   state change and the next command in the outbox.
5. Deadline worker: re-send the pending command (same operation id) on timeout, bounded; after
   the budget, compensate or go to MANUAL_REVIEW.
6. Tests: an end-to-end happy path with all three services and a real broker, insufficient stock,
   a decline, a capture failure after the commit, an unknown outcome, duplicate and out-of-order
   events, and a saga deadline.

## Known follow-ups

- Upgrade to Spring Boot 4.2.x and Spring Cloud 2026.0.x once springdoc supports it.
- Re-test google-java-format 1.37.0 with newer Spotless releases.
- Run the `Jenkinsfile` on a real Jenkins agent. Until then, report only local equivalents.
- Add a request-body size limit per service (Tomcat does not cap JSON bodies), together with
  the gateway limits in milestone 9.
- Consider keyset pagination for large catalogs. Offset paging is bounded by `max-page-number`.
- Purge expired idempotency records (retention P1D) with a bounded job.
