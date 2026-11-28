# Inventory service

Owns stock levels and reservations. It answers one question for the checkout saga: *can these
units be held for this order, and later be taken or given back?* The answer must stay correct
under concurrent requests, duplicate commands and crashes. The locking design is recorded in
[ADR 0004](../adr/0004-stock-locking-strategy.md).

> Status: reserve, stock administration and the concurrency tests are implemented. Commit,
> release, reversal and expiry follow in the next commit (milestone 3, part 2).

## Data model

```mermaid
erDiagram
  STOCK_ITEM ||--o{ STOCK_MOVEMENT : "history of"
  RESERVATION ||--o{ RESERVATION_LINE : contains
  STOCK_ITEM {
    varchar sku PK
    int on_hand "0..1e9"
    int reserved "0..on_hand"
    bigint version
  }
  RESERVATION {
    uuid id PK
    uuid order_id UK "idempotency key"
    varchar state "RESERVED|REJECTED|COMMITTED|RELEASED|EXPIRED|REVERSED"
    varchar reject_reason "only when REJECTED"
    timestamptz expires_at
  }
  RESERVATION_LINE {
    uuid reservation_id PK
    varchar sku PK
    int quantity "1..1000"
  }
  STOCK_MOVEMENT {
    bigint id PK
    varchar sku FK
    varchar kind "RECEIVE|ADJUST|RESERVE|RELEASE|EXPIRE|COMMIT|REVERSE"
    int on_hand_delta
    int reserved_delta
    uuid order_id
  }
```

`available = on_hand - reserved` is derived and never stored.
[`V1__create_inventory.sql`](../../services/inventory-service/src/main/resources/db/migration/V1__create_inventory.sql)
enforces `0 <= reserved <= on_hand <= 1e9`, the reservation state set, the rule that a reject
reason exists only on REJECTED, and the uniqueness of `order_id`.

## Reserve

```mermaid
sequenceDiagram
  participant C as Caller (order saga)
  participant S as InventoryService
  participant DB as PostgreSQL
  C->>S: reserve(orderId, lines, expiresAt)
  S->>S: canonicalize lines (sort by SKU, merge duplicates)
  S->>DB: INSERT reservation ... ON CONFLICT (order_id) DO NOTHING
  alt already exists
    S->>DB: SELECT reservation FOR UPDATE
    S-->>C: stored decision (replayed=true), or CONFLICT if lines differ
  else inserted
    S->>DB: SELECT stock_item WHERE sku = ANY(...) ORDER BY sku FOR UPDATE
    S->>S: check every line against the locked rows
    alt every line fits
      S->>DB: UPDATE stock_item SET reserved = reserved + q (guarded), per line
      S->>DB: INSERT stock_movement (RESERVE), per line
      S-->>C: RESERVED
    else any line fails
      S->>DB: UPDATE reservation SET state = 'REJECTED', reject_reason = ...
      S-->>C: REJECTED (INSUFFICIENT_STOCK or UNKNOWN_SKU), no stock changed
    end
  end
```

Properties covered by tests against real PostgreSQL:

| Property | Test |
|---|---|
| No oversell: 40 concurrent buyers for 10 units give exactly 10 grants, 30 rejections, 0 technical failures | `ReservationConcurrencyIT.concurrentReservationsNeverOversellASingleSku` (3 repetitions) |
| No deadlock with opposite client orders (A,B vs B,A), retry counter stays 0 | `multiSkuReservationsInOppositeOrderDoNotDeadlock` (3 repetitions) |
| Duplicate concurrent commands for one order reserve once | `duplicateConcurrentCommandsForOneOrderReserveOnce` (3 repetitions) |
| All-or-nothing across lines; unknown SKU holds nothing | `ReservationRulesIT` |
| Rejection is durable: a retry after restocking still gets REJECTED (same answer) | `rejectionIsDurableSoARetryGetsTheSameAnswerEvenAfterRestock` |
| Same order with different lines gives CONFLICT, no change | `sameOrderWithDifferentLinesIsAConflictAndChangesNothing` |
| Conservation: stock equals the sum of its movements, and reserved equals the live holds | `InventoryInvariants`, checked after every test |
| Why locking matters: an unprotected read-then-write promises one unit to 5 buyers | `UnsafeReadThenWriteBaselineIT` (test code only) |

Why a rejection is stored rather than retried: the saga needs a deterministic answer per order.
If a later retry could succeed because stock was added in between, a duplicated or late command
could flip a failed order into a reserved one after compensation already ran.

## Stock administration

- `POST /api/v1/admin/inventory/{sku}/receipts` adds received units and creates the record on
  first receipt.
- `POST /api/v1/admin/inventory/{sku}/adjustments` applies a signed correction. It can never
  take on-hand below `reserved`, so units promised to customers cannot be written off silently.
- Both require a reason and write an audited `stock_movement`. There is deliberately no endpoint
  that sets `on_hand` or `reserved` directly.

## API summary

| Method and path | Result |
|---|---|
| `POST /internal/v1/reservations` | 201 RESERVED or REJECTED (new decision); 200 replay; 409 `RESERVATION_CONFLICT`; 400 `INVALID_DEADLINE` or `VALIDATION_FAILED` |
| `GET /internal/v1/reservations/{orderId}` | 200, or 404 `RESERVATION_NOT_FOUND` |
| `GET /api/v1/admin/inventory/{sku}` | 200 `{onHand, reserved, available}`, or 404 |
| `POST .../receipts`, `.../adjustments` | 200, 404 `STOCK_ITEM_NOT_FOUND`, 409 `STOCK_ADJUSTMENT_REJECTED` |

`/internal/**` routes are service-to-service commands. The saga will send the same commands over
Kafka (milestones 5-8), and the gateway never exposes these routes. Contract:
[`contracts/openapi/inventory-service.json`](../../contracts/openapi/inventory-service.json).

## Configuration

| Variable or property | Default | Meaning |
|---|---|---|
| `INVENTORY_DB_URL` / `INVENTORY_DB_USER` | `jdbc:postgresql://127.0.0.1:5432/inventory` / `inventory_app` | |
| `INVENTORY_DB_PASSWORD` | none: startup fails with a clear message | |
| `commerceflow.inventory.max-reservation-ttl` | `PT1H` | Upper bound on `expiresAt - now` |
| `commerceflow.inventory.retry.max-attempts` | 3 | Lock-conflict retries |
| `SERVER_PORT` | 8083 | Loopback bind by default |
