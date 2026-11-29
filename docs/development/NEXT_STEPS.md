# Next steps

Updated at the end of every milestone. Start a new session by reading this file and
`PROJECT_STATUS.md`, then run `git status`, `git log --oneline -5` and `git fetch` to compare
with `origin/main`.

## Immediately next: milestone 8 part 2 (compensation and reconciliation)

Part 1 (forward path) is done. Next:

1. Compensation in `CheckoutSaga`:
   - A decline or authorization failure: RELEASE.
   - A commit rejection (expired or not allowed): VOID.
   - A capture failure: REVERSE plus VOID.
   - Confirmations remove each pending compensation; the saga is FAILED when none remain.
   - A failed compensation leads to MANUAL_REVIEW. PaymentOutcomeUnknown (any operation) also
     leads to MANUAL_REVIEW.
   - In MANUAL_REVIEW, record late facts in `review_note`; never apply them automatically.
2. A deadline worker. Re-send the commands of the current step with the same operation ids,
   with doubling deadlines. When the budget runs out, RESERVING compensates with RELEASE and
   every other state goes to MANUAL_REVIEW.
3. Operator API under `/api/v1/admin/orders/{id}/saga`: GET (state and audit) and POST `/retry`,
   which re-sends the pending commands and writes an audit row. Both need explicit
   `operations-admin` security matchers.
4. Simulator amount markers so separate processes can reach capture failure and manual review
   (no control endpoint).
5. Six Mermaid diagrams: success, insufficient stock, payment decline, provider ambiguity,
   broker crash, compensation retry.
6. A cross-service run on a real broker: a process-level integration-tests module that launches
   the jars, with a test-only token issuer.

## Known follow-ups

- Upgrade to Spring Boot 4.2.x and Spring Cloud 2026.0.x once springdoc supports it.
- Re-test google-java-format 1.37.0 with newer Spotless releases.
- Run the `Jenkinsfile` on a real Jenkins agent. Until then, report only local equivalents.
- Add a request-body size limit per service (Tomcat does not cap JSON bodies), together with
  the gateway limits in milestone 9.
- Consider keyset pagination for large catalogs. Offset paging is bounded by `max-page-number`.
- Purge expired idempotency records (retention P1D) with a bounded job.
