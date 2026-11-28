# ADR 0004: Stock reservations with row locks in a global order, decided under lock

- Status: accepted
- Date: 2026-11-29

## Context

Many orders compete for the same SKUs. A reservation may cover several SKUs and must be
all-or-nothing. Inventory may run as several replicas against one database, so JVM locks
(`synchronized`, `ReentrantLock`) cannot protect stock. The candidates were:

1. **Read, check in Java, write**, with no lock. It loses updates and oversells.
   `UnsafeReadThenWriteBaselineIT` shows this deterministically: five buyers are each told
   they reserved the single last unit.
2. **A guarded atomic update per line**, `UPDATE ... SET reserved = reserved + q WHERE
   on_hand - reserved >= q`. This is safe for one line. For several lines, a failure on line 2
   must undo line 1, through a savepoint or a full rollback, and a rejection then needs a
   separate write after the rollback.
3. **SERIALIZABLE isolation** with retry on serialization failure. This is correct, but
   contention on hot SKUs turns into frequent aborts and retries.
4. **Lock all requested rows (`SELECT ... FOR UPDATE ORDER BY sku`), decide, then write.**

## Decision

Option 4, at READ COMMITTED:

- **Global lock order:** first the reservation row, then stock rows in ascending SKU order.
  Requests are canonicalized (sorted, duplicate SKUs merged) before any lock is taken. Every
  code path that touches several rows follows this order, including the expiry worker, which
  processes one reservation per transaction for exactly this reason.
- **The decision is made while every involved row is locked.** Either all lines are applied,
  or the reservation is stored as REJECTED with a reason, in the same transaction. There is no
  window between a rollback and a separate "record the rejection" step.
- **The stock write stays guarded** (`WHERE ... on_hand + d >= reserved + r`) and the database
  keeps `CHECK (0 <= reserved <= on_hand)`. A logic bug fails loudly instead of corrupting stock.
- **Idempotency by business key.** `reservation.order_id` is unique. The insert uses
  `ON CONFLICT DO NOTHING`, so a duplicate command waits for the first one, then reads and
  replays its stored decision. Its own transaction is never aborted.
- **Bounded waits.** `lock_timeout=2s` and `statement_timeout=5s`. Lock failures (deadlock or
  timeout) are retried at most 3 times with jittered backoff and counted in
  `inventory.transaction.retries`. With the global order, deadlocks should not happen at all,
  and the tests assert that the counter stays at 0.
- **Audit ledger.** Every change to `on_hand` or `reserved` appends a `stock_movement` row in
  the same transaction. Tests check conservation: each stock row equals the sum of its movements.

## Consequences

- Contention on one hot SKU serializes reservations for that SKU. This is the price of
  correctness, and it is bounded by short transactions. Throughput under contention will be
  measured in milestone 14, not assumed.
- Locks are held only for the duration of a few indexed statements. No network call ever
  happens inside these transactions.
- These tests demonstrate the properties under the interleavings they exercise. They are not
  a proof for all interleavings.
