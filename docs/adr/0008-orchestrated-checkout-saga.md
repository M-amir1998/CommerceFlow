# ADR 0008: Orchestrated checkout saga, order of effects, and no distributed transaction

- Status: accepted
- Date: 2026-11-29

## Context

A checkout changes three databases (orders, inventory, payments) and an external-style provider.
No single transaction can span them. The options were:

1. **Two-phase commit (XA)** across the databases. It needs a transaction coordinator and
   XA-capable resources. A crashed coordinator leaves locks held "in doubt". It cannot include
   the payment provider at all, and it couples every service's availability to every other's.
2. **Choreography:** each service reacts to the others' events. There is no central place that
   knows an order's state, and compensation logic is spread across services.
3. **Orchestration:** one owner (the order service) holds the workflow state, sends commands
   and reacts to facts.

## Decision

- **Orchestrated saga in the order service**, as a small, explicit state machine
  (`CheckoutSaga`). No generic workflow engine.
- **State lives on the order row:** state, operation ids, outstanding compensations, step
  deadline and attempts. Each transition is one local transaction: inbox insert, state change,
  and outgoing commands in the outbox.
- **Order of effects:** reserve stock, authorize payment, commit stock, capture payment,
  confirm.
  - A decline happens before any stock is committed, so compensation is a release.
  - Money is captured only after the stock is definitely allocated. If the capture fails, the
    compensation is an exactly-once stock reversal plus a void, with no refund needed.
  - The alternative, capturing before committing stock, would need refunds whenever a commit
    fails.
- **Operation ids are chosen by the saga** (authorization, capture, void) and reused on every
  re-send, so receivers deduplicate them.
- **Every fact is checked** against the order state table and the expected operation id.
  Anything that does not fit is ignored and counted, never applied and never dead-lettered.
- **Unresolvable outcomes go to MANUAL_REVIEW.** They are never reported as success or as a
  finished failure.

## Consequences

- At every moment the order shows where the checkout stands, including intermediate states. It
  is not "atomic", and the docs say so.
- Safety (no oversell, no double charge, no confirmed order without capture and committed stock)
  holds under all tested failures. Liveness (eventually CONFIRMED or FAILED) needs the services,
  the broker and the database to come back. Step deadlines and reconciliation are bounded
  backstops.
- The order service is a coordination point, but not a single point of truth for other data.
  Inventory and payments remain authoritative for stock and money.
