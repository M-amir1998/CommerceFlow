# Checkout saga

Design decision: [ADR 0008](../adr/0008-orchestrated-checkout-saga.md). Code:
[`CheckoutSaga`](../../services/order-service/src/main/java/io/github/mamir1998/commerceflow/order/application/saga/CheckoutSaga.java)
(pure decisions) and
[`SagaCoordinator`](../../services/order-service/src/main/java/io/github/mamir1998/commerceflow/order/application/saga/SagaCoordinator.java)
(lock, decide, persist, emit).

> Status (milestone 8): implemented and tested inside the order service, and **end to end across
> the real services** (separate processes, real broker, real PostgreSQL); see below.

## Happy path

```mermaid
sequenceDiagram
  participant C as Customer
  participant O as Order saga
  participant I as Inventory
  participant P as Payment (simulated)
  C->>O: POST /orders
  Note over O: tx: order RESERVING + OrderPlaced + ReserveInventory (outbox)
  O-->>C: 202 Accepted
  O->>I: ReserveInventory
  I-->>O: InventoryReserved
  Note over O: AUTHORIZING, new authorization id
  O->>P: AuthorizePayment(authorizationId)
  P-->>O: PaymentAuthorized(authorizationId)
  Note over O: COMMITTING_STOCK
  O->>I: CommitInventory
  I-->>O: InventoryCommitted
  Note over O: CAPTURING, new capture id
  O->>P: CapturePayment(captureId, authorizationId)
  P-->>O: PaymentCaptured(captureId)
  Note over O: CONFIRMED, publishes OrderConfirmed
```

## Insufficient stock

```mermaid
sequenceDiagram
  participant O as Order saga
  participant I as Inventory
  O->>I: ReserveInventory
  I-->>O: InventoryReservationRejected(INSUFFICIENT_STOCK)
  Note over O: FAILED (nothing held), publishes OrderFailed
```

A rejection for any other reason, for example `DEADLINE_PASSED` on a re-sent reserve, does not
prove that nothing is held. The saga therefore goes to COMPENSATING and releases first;
releasing is always safe.

## Payment decline

```mermaid
sequenceDiagram
  participant O as Order saga
  participant I as Inventory
  participant P as Payment
  O->>P: AuthorizePayment(authorizationId)
  P-->>O: PaymentDeclined
  Note over O: COMPENSATING, pending {RELEASE}
  O->>I: ReleaseInventory
  I-->>O: InventoryReleased
  Note over O: FAILED (PAYMENT_DECLINED), publishes OrderFailed
```

## Capture failure after the stock commit

```mermaid
sequenceDiagram
  participant O as Order saga
  participant I as Inventory
  participant P as Payment
  O->>P: CapturePayment(captureId)
  P-->>O: PaymentOperationFailed(CAPTURE, CAPTURE_REJECTED)
  Note over O: COMPENSATING, pending {REVERSE, VOID}, new voidId
  O->>I: ReverseInventory (on-hand restored exactly once)
  O->>P: VoidPayment(voidId)
  I-->>O: InventoryReversed
  P-->>O: PaymentVoided(voidId)
  Note over O: FAILED only after both are confirmed (any order)
```

## Provider ambiguity (unknown outcome)

```mermaid
sequenceDiagram
  participant O as Order saga
  participant P as Payment service
  participant S as Simulated provider
  O->>P: AuthorizePayment(authorizationId)
  P->>S: execute(authorizationId)
  S--xP: timeout (may or may not have applied)
  Note over P: UNKNOWN; reconciler looks up authorizationId
  alt provider record found
    P-->>O: PaymentAuthorized (or Declined): saga continues normally
  else provider unreachable for 5 attempts
    P-->>O: PaymentOutcomeUnknown (once)
    Note over O: MANUAL_REVIEW, publishes OrderNeedsReview; no capture, no compensation guess
  end
```

## Broker outage during checkout

```mermaid
sequenceDiagram
  participant O as Order service
  participant DB as orders DB
  participant K as Kafka
  participant I as Inventory
  O->>DB: tx: state AUTHORIZING + AuthorizePayment in outbox
  O-xK: relay cannot publish (broker down): row stays PENDING, backoff capped at 30 s
  Note over O,K: no message is lost; the saga waits; its deadline is a backstop
  K-->>O: broker back
  O->>K: relay publishes the backlog in per-order order
  K->>I: commands are delivered; duplicates are absorbed by the inbox
```

## Compensation retry (lost answer)

```mermaid
sequenceDiagram
  participant W as Deadline worker
  participant O as Order saga
  participant I as Inventory
  Note over O: COMPENSATING {RELEASE}, deadline passed (InventoryReleased lost)
  W->>O: lock order, onDeadline
  O->>I: ReleaseInventory (same order id, attempt 2)
  I-->>O: InventoryReleased (release is idempotent: replayed answer)
  Note over O: FAILED
  Note over W: after the budget the order goes to MANUAL_REVIEW, never to a guessed outcome
```

## Deadlines and operator actions

| Waiting in | Re-send (budget) | When exhausted |
|---|---|---|
| RESERVING | `ReserveInventory` (5) | COMPENSATING {RELEASE}, as a hold may exist |
| AUTHORIZING | `AuthorizePayment`, same authorization id (10) | MANUAL_REVIEW. Normally `PaymentOutcomeUnknown` arrives much earlier |
| COMMITTING_STOCK | `CommitInventory` (5) | MANUAL_REVIEW |
| CAPTURING | `CapturePayment`, same capture id (10) | MANUAL_REVIEW |
| COMPENSATING | all outstanding compensations (10) | MANUAL_REVIEW |

Deadlines start at 10 s and double up to 2 min per re-send. They are persisted, so a restart
loses nothing, and there is no sleeping thread per order. The reservation TTL (30 min) exceeds
the budget up to the stock commit.

Operator API (`operations-admin`):

- `GET /api/v1/admin/orders/{id}/saga` shows state, operation ids, outstanding compensations,
  the deadline, what the saga is waiting for, and the audit trail.
- `POST /api/v1/admin/orders/{id}/saga/retry` re-sends the pending commands with their
  original operation ids. It is audited, including refusals for finished sagas.
- There is deliberately no endpoint that sets a state. Resolving MANUAL_REVIEW orders is a
  documented runbook procedure (milestone 12).

## End-to-end evidence (`integration-tests`)

`CheckoutEndToEndIT` starts PostgreSQL (the real init script creates every service database),
one Kafka broker with the real topics, and a **test-only OIDC issuer**: WireMock serves a JWKS
for an RSA key generated per run. It then launches the product, inventory, payment and order
**jars as separate processes** (256 MB heap each) and drives them over HTTP with signed tokens.

| Scenario | Asserted outcome |
|---|---|
| Happy path (2 units) | CONFIRMED; on-hand 10 -> 8, reserved 0; ledger `AUTHORIZED:2598, CAPTURED:2598` |
| Insufficient stock | FAILED; nothing reserved; no ledger entry |
| Payment declined (price ...401) | FAILED; stock released (reserved 0, on-hand unchanged); no ledger entry |
| Capture rejected after stock commit (price ...402) | FAILED; stock reversed (on-hand back to 5); ledger `AUTHORIZED, VOIDED` |
| Unconfirmable payment (price ...505) | MANUAL_REVIEW; no ledger entry |
| Same Idempotency-Key twice; another customer; no token | one order; 404 for the other customer; 401 without a token |
| 20 concurrent buyers, 5 units | exactly 5 CONFIRMED and 15 FAILED; on-hand 0, reserved 0 |

The recorded run took 60 s for all 7 scenarios on the development laptop. Service logs are
written to `integration-tests/target/e2e-logs/`. The saga transitions in those logs matched the
scenarios: 7 confirmations, 16 reservation failures, and the expected compensation and review
paths.

```bash
./mvnw -Pintegration verify     # builds the jars, then runs every IT including the end-to-end suite
./mvnw -Pintegration -pl integration-tests verify   # end-to-end only (jars must already be built)
```

Stop the Compose stack first (`docker compose stop`). The suite runs its own PostgreSQL and
Kafka containers plus four JVMs.

## Rules every transition follows

| Rule | Why |
|---|---|
| Lock the order row first (`FOR UPDATE`), then decide, persist and write to the outbox, all in one transaction | All writers of one saga are serialized, so its messages leave in decision order |
| Inbox insert `(order-saga, eventId)` in the same transaction | Redelivered facts are no-ops |
| A fact must match the current state **and** the expected operation id | Late, replayed or foreign facts cannot advance or rewind the order |
| Ignored facts are counted (`saga.events.ignored{reason}`) and logged, never thrown | A harmless late event must not retry into the DLQ |
| Each transition resets the step attempts and sets a new deadline; terminal states clear it | The deadline worker only sees sagas that are actually waiting |

## Tests

| Property | Test |
|---|---|
| Placement starts the saga atomically (RESERVING with `ReserveInventory` in the same transaction) | `SagaCoordinatorIT.placingAnOrderStartsTheSagaInTheSameTransaction` |
| Happy path: one command per step, `OrderConfirmed` with an opaque customer ref | `happyPathConfirmsTheOrderWithOneCommandPerStep` |
| Duplicate facts are no-ops | `duplicateFactsAreNoOps` |
| Stale, foreign-operation and unknown-order facts change nothing | `staleAndForeignFactsAreIgnoredAndChangeNothing` |
| Insufficient stock gives FAILED with `OrderFailed` | `insufficientStockFailsTheOrderAndAnnouncesIt` |
| Commands carry causation id and aggregate version | `commandsCarryCausationAndAggregateVersion` |
| Every decision rule in isolation | `CheckoutSagaTest`, `CheckoutSagaCompensationTest` |
| Decline releases stock, then FAILED | `SagaCoordinatorIT.declinedPaymentReleasesStockAndOnlyThenFails` |
| Capture failure: reverse plus void, then FAILED | `captureFailureReversesStockAndVoidsTheAuthorization` |
| Unknown payment outcome leads to MANUAL_REVIEW | `unknownPaymentOutcomeSendsTheOrderToManualReview` |
| Overdue step re-sent with the same operation id | `overdueStepsAreResentWithTheSameOperationId` |
| Exhausted reservation budget releases stock | `anUnansweredReservationIsReleasedWhenItsBudgetIsExhausted` |
| Operator retry audited; refused for finished sagas | `operatorRetry...` (2) |
| Admin API only for `operations-admin` | `SagaAdminApiIT` |
