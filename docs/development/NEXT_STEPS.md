# Next steps

Updated at the end of every milestone. Start a new session by reading this file and
`PROJECT_STATUS.md`, then run `git status`, `git log --oneline -5` and `git fetch` to compare
with `origin/main`.

## Immediately next: milestone 7 (simulated payment service)

1. New `services/payment-service` with a `payments` database: add it to the init script,
   `.env.example` and compose.yaml, then run `scripts/provision-databases.sh`.
2. Simulated provider as a separate component with its own durable table (the provider ledger),
   keyed by `operationId` (provider-side idempotency) and offering query-by-key. Scenarios are
   chosen by amount or SKU marker: success, decline, transient failure, delay, ambiguous timeout
   (effect applied, response lost).
3. Payment service: `payment_operation` (intent persisted before the provider call, with a lease),
   the provider call outside any transaction, then the result plus an outbox fact in one
   transaction. An append-only `payment_ledger`. Guards: capture <= authorized, refund <=
   captured, one successful capture per operation.
4. Reconciliation: for UNKNOWN or leased-but-crashed operations, query the provider by the same
   operationId before anything else. If still unknown, publish `PaymentOutcomeUnknown` and leave
   the order to manual review.
5. Kafka consumer for `payment.commands` (inbox, same pattern as inventory) and replies on
   `payment.events`.
6. Tests: a crash after the provider side effect before local recording (reconcile gives one
   capture), a duplicate capture command, a decline, a timeout, a double refund, an unauthorized
   capture, a late response, retry exhaustion.

## Known follow-ups

- Upgrade to Spring Boot 4.2.x and Spring Cloud 2026.0.x once springdoc supports it.
- Re-test google-java-format 1.37.0 with newer Spotless releases.
- Run the `Jenkinsfile` on a real Jenkins agent. Until then, report only local equivalents.
- Add a request-body size limit per service (Tomcat does not cap JSON bodies), together with
  the gateway limits in milestone 9.
- Consider keyset pagination for large catalogs. Offset paging is bounded by `max-page-number`.
- Purge expired idempotency records (retention P1D) with a bounded job.
