# Checkout saga

Design decision: [ADR 0008](../adr/0008-orchestrated-checkout-saga.md). Code:
[`CheckoutSaga`](../../services/order-service/src/main/java/io/github/mamir1998/commerceflow/order/application/saga/CheckoutSaga.java)
(pure decisions) and
[`SagaCoordinator`](../../services/order-service/src/main/java/io/github/mamir1998/commerceflow/order/application/saga/SagaCoordinator.java)
(lock, decide, persist, emit).

> Status (milestone 8, part 1): the forward path, stock rejections, dedup and stale handling are
> implemented and tested. Payment and capture compensation, deadlines and operator retry follow
> in part 2.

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
| Every decision rule in isolation | `CheckoutSagaTest` |
