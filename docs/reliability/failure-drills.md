# Failure drills and acceptance scenarios

Every scenario from the specification, mapped to the test that exercises it. Two kinds of tests:

- **Drills** (`integration-tests/.../FailureDrillsIT`): real processes and containers. Service
  processes are killed with no graceful shutdown, and the broker or database container is frozen
  with `docker pause`. Faults touch only the test's own processes and containers.
- **Focused scenarios**: service integration tests against real PostgreSQL and Kafka
  (Testcontainers), using the deterministic fault hooks at the risky boundaries (after a commit
  before the ack, after a publish before the mark, after the provider charged before the record).

Each drill states its invariants first and checks them after recovery: through the public and
admin APIs, and through independent read-only database queries (test code only; the services
never read each other's databases). **Safety** and **liveness** are reported separately:

| Safety (must never break) | Liveness (must happen once the dependency is back) |
|---|---|
| A customer is charged at most once per order (counted at the simulated provider itself) | Every accepted order reaches CONFIRMED, FAILED or MANUAL_REVIEW |
| Stock is never oversold, and on hand and reserved stay consistent | Reservations of failed orders are released |
| No 202 without a stored order; no CONFIRMED without stock committed and payment captured | Backlogs (outbox, consumer lag) drain |

## Drill results (recorded run)

Run on 2026-11-29 (`./mvnw -Pintegration -pl integration-tests verify -Dit.test=FailureDrillsIT`,
7/7 passed, 341 s), on the laptop described in [local-stack.md](../development/local-stack.md).
Saga timing for this suite: step timeout 5 s, doubling to at most 10 s, with the default budgets,
except where a drill says otherwise. Times are wall-clock from the test.

| Drill | Fault | Result |
|---|---|---|
| Payment service killed during checkout | kill -9, order waits in AUTHORIZING, restart | CONFIRMED 31.1 s after the service was ready (restart took 8.6 s); provider charged once |
| Inventory service killed during checkout | kill -9, order waits in RESERVING (commands re-sent), restart | CONFIRMED 34.5 s after ready (restart 8.0 s); stock 20 to 19, reserved 0, one capture |
| Order service killed right after a 202 | kill -9 within milliseconds of accepting, restart | CONFIRMED 38.7 s after ready (restart 8.6 s); retried POST returned the same order |
| Kafka frozen | docker pause on the broker for 10.3 s, 3 orders placed meanwhile | 3 orders accepted (202) during the outage, none progressed; all CONFIRMED 4.2 s after unpause; outbox empty |
| PostgreSQL frozen | docker pause on the database server (all services) during an order request | HTTP 500 after 5.1 s (no order created); first order accepted 1.1 s after unpause, then CONFIRMED |
| Slow payment provider | 3 s latency per provider call (authorize and capture) | CONFIRMED 8.9 s after placing (warm consumers; 6 s of it provider latency); one capture |
| Saga step budget exhausted | inventory down longer than the RESERVING budget (2 re-sends of 1 s and 2 s) | COMPENSATING 6.0 s after the order; FAILED 31.9 s after inventory was ready; stock untouched (20, 0 reserved); never charged |

Reading the numbers:

- After a kill, the restarted service is ready in about 8 to 9 s. The order then completes about
  31 to 39 s later. That wait is the Kafka consumer group: the dead member keeps its partitions
  until its 45 s session timeout runs out (finding 2 below).
- In every crash drill, the provider shows exactly one approved charge per operation, although
  commands were re-sent while the service was down.
- During the 10 s Kafka freeze, orders were still accepted, because the outbox decouples
  acceptance from the broker. They completed 4 s after the broker returned.
- With PostgreSQL frozen, the request failed with a 500 after 5.1 s and created no order. In this
  run the request needed a new connection and hit the pool's 3 s acquisition timeout. In an
  earlier run, a request on an already-open connection hung until the client's 30 s timeout
  (finding 1). With the socket timeout added since, that path is bounded at about 10 s, but this
  recorded run did not take that path, and the drill does not force it.


## Alert drill on the observe stack

Run on 2026-11-29 against the Compose stack with `compose.observe.yaml` (Prometheus 3.16,
scrape and evaluation interval 15 s). Times are UTC from the drill script, which printed
only states, never tokens.

**Dead letter.** At 13:34:59, one malformed record was written to `inventory.commands` with
`kafka-console-producer`. The inventory consumer sent it to `inventory.commands.dlq` at 13:35:04
(`messaging_dead_lettered_total{topic="inventory.commands"} = 1`).
`tools/dlq-redrive list` showed it as `0:0 key=drill-key ... exception=...ListenerExecutionFailedException bytes=29`.
The dry-run redrive answered `WOULD_REDRIVE_TO_inventory.commands`, and nothing was sent,
because redriving poison before fixing its cause only dead-letters it again.

- First finding: **the alert did not fire.** The counter is created on the first dead letter, so
  its first sample is already 1 and `increase()` sees no change. The rule now also matches
  series that are new in the window. After reloading Prometheus, `MessagesDeadLettered` was
  **firing** for `inventory-service` / `inventory.commands`, and it resolved by itself when the
  10-minute window passed.

**Stuck order.** payment-service was stopped, and an order was placed through the gateway; it
waited in AUTHORIZING.

- Second finding: **`StuckOrders` could not fire.** In the first run (13:37 to 13:45) the
  "oldest running saga" age never exceeded 122 s although the order had been stuck for 8 minutes:
  it was measured from `updated_at`, which every deadline re-send touches. It is now measured
  from `created_at` (regression test in `ObservabilityIT`).
- Rerun with the fix: order placed at 13:48:36. The age passed 180 s, so `StuckOrders` was
  **pending** at 13:52:25 and **firing** at 13:54:19, after the rule's 2-minute `for`.
  payment-service was started at 13:54:19. The order was CONFIRMED by 13:54:56 (checked in the payments
  database: one approved authorization, one approved capture), and the alert **resolved** at
  13:55:17.

## Scenario coverage

| Scenario (specification) | Where | Test |
|---|---|---|
| Duplicate command | payment, inventory | `PaymentProcessorIT.duplicateAndResentCommandsNeverChargeTwice`, `ReservationConcurrencyIT.duplicateConcurrentCommandsForOneOrderReserveOnce` |
| Duplicate result (fact) | order saga | `SagaCoordinatorIT.duplicateFactsAreNoOps`, `InventoryMessagingIT.redeliveryAfterCommitBeforeAckIsAbsorbedByTheInbox` |
| Stale or out-of-order event | order saga, inventory | `CheckoutSagaTest.staleEventsAreIgnoredNotApplied`, `SagaCoordinatorIT.staleAndForeignFactsAreIgnoredAndChangeNothing`, `ReservationLifecycleIT.releaseBeforeReserveLeavesATombstoneSoTheLateReserveHoldsNothing`, `CheckoutSagaCompensationTest.lateFactsInManualReviewAreRecordedButNeverApplied` |
| Kafka down, then recovery | all | Drill "Kafka frozen"; `OutboxRelayIT.brokerOutageKeepsMessagesPendingAndTheBacklogDrainsAfterRecovery` |
| Inventory service down | real processes | Drill "Inventory service killed" |
| Database down | real processes, consumers | Drill "PostgreSQL frozen"; `FailureClassificationTest.consumerRetriesDatabaseOutagesIndefinitelyButNotDataErrors` |
| Redis down | product cache, gateway | `ProductCacheIT.aRedisOutageDegradesToTheDatabaseAndTheBreakerSkipsRedisUntilItRecovers`, `RateLimitIT.whenRedisIsDownOrderWritesFailClosedAndReadsFailOpen` |
| Catalog down | order placement | `OrderIdempotencyIT.catalogOutageCreatesNothingSoTheSameKeyWorksLater`, `ResilientCatalogPortTest` |
| Slow payment | real processes | Drill "Slow payment provider" |
| Declined payment | real processes | `CheckoutEndToEndIT.declinedPaymentFailsAndReleasesTheStock` |
| Ambiguous provider timeout | payment, real processes | `PaymentProcessorIT.ambiguousTimeoutBecomesUnknownAndIsReconciledWithoutASecondCharge`, `PaymentProcessorIT.crashAfterTheProviderChargedIsReconciledToExactlyOneCapture`, `CheckoutEndToEndIT.unconfirmablePaymentGoesToManualReviewWithoutCapture` |
| Worker crash and restart | real processes, outbox, notifications | Drills "Payment, inventory and order service killed"; `OutboxRelayIT.crashAfterPublishBeforeMarkRepublishesWithTheSameEventId`; `NotificationServiceIT.anExpiredLeaseIsReclaimedAfterACrashMidDelivery` |
| Saga deadline | real processes, saga | Drill "Saga step budget exhausted"; `CheckoutSagaCompensationTest.exhaustedBudgetsReleaseAnUnansweredReservationButReviewEverythingLater` |
| DLQ redrive | tool | `DlqRedriveIT` (see [the runbook](../operations/dlq-redrive.md)); poison handling: `InventoryMessagingIT.poisonMessagesGoToTheDeadLetterTopicWithSafeDiagnostics` |
| Insufficient stock | real processes | `CheckoutEndToEndIT.insufficientStockFailsWithoutTouchingStockOrMoney` |
| Concurrent oversell attempt | real processes, inventory | `CheckoutEndToEndIT.limitedStockUnderConcurrentCheckoutsNeverOversells` (20 buyers, 5 units); `ReservationConcurrencyIT`; `UnsafeReadThenWriteBaselineIT` (shows the bug the design prevents) |
| Security acceptance | real processes | `CheckoutEndToEndIT.everyServiceRejectsForgedExpiredOrMisaddressedTokens`, `KeycloakRealmIT` |

## Findings (defects and behaviors these drills exposed)

1. **A frozen database hung requests indefinitely.** `statement_timeout` and `lock_timeout` are
   enforced by the server, and a frozen server enforces nothing. A request on an
   already-open pooled connection waited until the HTTP client gave up (30 s). The first run
   passed by luck: it needed a new connection and hit the 3 s pool timeout. Fixed: a JDBC
   client-side `socketTimeout` of 10 s and a `connectTimeout` of 3 s in every service.
2. **Recovery after a crash is dominated by the Kafka consumer-group session timeout.** After a
   killed service is ready again, its new consumer gets the partitions only once the broker
   declares the dead member gone. That is 45 s (the client default) after the crash, measured as
   about 30 to 39 s after the restart. Not changed yet. Options, with trade-offs: static
   membership (`group.instance.id` per replica, so a restarted instance reclaims its partitions
   without a rebalance), or a shorter `session.timeout.ms` (faster failover, but more spurious
   rebalances during GC pauses). Recorded in NEXT_STEPS.
3. **An unconfirmable compensation goes to MANUAL_REVIEW, not FAILED.** In the first version of
   the deadline drill, inventory stayed down longer than the compensation budget. The saga
   could not confirm that the reservation was released, so it escalated to manual review instead
   of claiming FAILED. That is the designed, safe outcome. The drill now restores inventory while
   the release is being retried and checks FAILED with the stock untouched. The escalation path
   is covered by `CheckoutSagaCompensationTest`.
4. **Two alerts could not fire** (see the alert drill above): `MessagesDeadLettered` on the
   first dead letter after a start, and `StuckOrders` at all. Both are fixed and seen firing.
5. **Measuring slow-provider latency right after a restart measures the rebalance.** The first
   slow-payment run reported 39 s for two 3 s provider calls. With warm consumers it is about 9 s.

## Not covered

- Network partitions between specific services (no Toxiproxy). Only a whole container freeze and
  a process kill are exercised.
- Broker data loss (the single broker's volume is not deleted mid-run). The development
  topology has replication factor 1 and does not survive that.
- Several replicas of one service with concurrent crashes. Concurrency is tested within one
  process and across processes, but not under rolling failures.
- Clock skew between hosts.
