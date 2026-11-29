# Product (catalog) service

Owns products, SKUs, prices and the product lifecycle. Other services never read its database.
They use its HTTP API, and later its events.

## Data model

```mermaid
erDiagram
  PRODUCT {
    uuid id PK
    varchar_40 sku UK "COLLATE C, ^[A-Z0-9][A-Z0-9-]{2,39}$"
    varchar_200 name "non-blank"
    bigint price_minor "> 0, integer minor units"
    varchar_3 currency "^[A-Z]{3}$"
    varchar_16 status "ACTIVE | INACTIVE"
    bigint version "optimistic lock"
    timestamptz created_at
    timestamptz updated_at ">= created_at"
  }
```

Migrations: [`V1__create_product.sql`](../../services/product-service/src/main/resources/db/migration/V1__create_product.sql)
(table and CHECK constraints) and
[`V2__index_product_listing.sql`](../../services/product-service/src/main/resources/db/migration/V2__index_product_listing.sql)
(list indexes). Hibernate runs with `ddl-auto=validate`. Flyway is the only thing that changes
the schema.

## Invariants and where they are enforced

| Invariant | Java | Database | Test |
|---|---|---|---|
| Price strictly positive, integer minor units | `Product`, `Money` | `ck_product_price_positive` | `ProductTest`, `ProductPersistenceIT` |
| SKU canonical (upper case, allowed chars) | `Sku` | `ck_product_sku_format` | `SkuTest`, `ProductPersistenceIT` |
| SKU unique, also under concurrent creates | pre-check in service | `uq_product_sku` | `concurrentCreatesOfOneSkuProduceExactlyOneProduct` |
| No lost updates | `If-Match` version check | `UPDATE ... WHERE version = ?` (Hibernate `@Version`) | `concurrentUpdatesFromTheSameVersionLetExactlyOneWin` |
| One configured currency | `ProductCatalogService` | `ck_product_currency_format` (format only) | `ProductCatalogServiceTest` |

## API

Base path `/api/v1`. Money is always `{"amountMinor": <long>, "currency": "EUR"}`.
Errors are RFC 9457 `application/problem+json` with a stable `code`. Contract:
[`contracts/openapi/product-service.json`](../../contracts/openapi/product-service.json). A
contract test (`OpenApiContractIT`) fails if the running code drifts from it.

| Method and path | Purpose | Success | Notable errors |
|---|---|---|---|
| `GET /products` | Active products; `skuPrefix`, `minPrice`, `maxPrice`, `sort`, `page`, `size` | 200 | 400 `INVALID_QUERY` |
| `GET /products/{id}` | One product (any status), `ETag` = version | 200 | 404 `PRODUCT_NOT_FOUND` |
| `GET /products/by-sku/{sku}` | Lookup by business key | 200 | 404 |
| `GET /products/lookup?skus=A,B` | Batch lookup of 1-50 SKUs in one query (used by the order service to snapshot prices); unknown SKUs omitted, inactive ones returned with status | 200 | 400 `INVALID_QUERY` |
| `POST /admin/products` | Create | 201 + `Location` + `ETag` | 400 `VALIDATION_FAILED`, `CURRENCY_NOT_SUPPORTED`; 409 `DUPLICATE_SKU` |
| `PUT /admin/products/{id}` | Replace name and price; requires `If-Match` | 200 | 428 `PRECONDITION_REQUIRED`; 412 `STALE_VERSION` |
| `POST /admin/products/{id}/deactivate` and `/activate` | Lifecycle; requires `If-Match`; idempotent | 200 | 428, 412 |
| `GET /admin/products` | Like the public list, plus a `status` filter | 200 | 400 |

Rules for list queries:

- `sort` is `field[,asc|desc]`, and the field must be one of `createdAt`, `name`, `price` or `sku`.
  Anything else is rejected, and user input never becomes SQL text.
- `size` is 1-100 (default 20) and `page` is 0-10000, which bounds `OFFSET` cost.
- Every sort adds `id` as a tie-breaker, so pages never overlap or skip rows while data is stable.
  Offset pagination can still shift when rows are inserted between page requests. That is
  acceptable for a catalog. Order history (milestone 4) will use keyset pagination.

Unknown JSON properties are rejected with 400. A client cannot set `status`, `version` or
timestamps through the create or update bodies (protection against mass assignment).

## Deactivation and pending orders

When the order service accepts an order, it snapshots each line's SKU, unit price and the
product `version` it saw. If an admin deactivates or reprices the product afterwards:

- The pending order keeps its snapshot price. Its total is never recalculated.
- Deactivation stops new orders only. An already accepted order continues through the saga.
  Inventory reservation, not catalog status, decides whether stock exists.
- To stop selling stock that is already promised, use an inventory adjustment (milestone 3),
  not catalog deactivation.

This keeps the catalog out of the checkout's consistency path. A catalog change can never
invalidate or silently alter an order the customer has already submitted.

## Concurrency and transactions

- Isolation is READ COMMITTED (the PostgreSQL default). Writes rely on constraints and versioned
  updates, not on stronger isolation.
- Each use case is one short transaction (`ProductCatalogService`). No HTTP or broker call ever
  happens inside a transaction.
- Server-side limits are set on every connection: `statement_timeout=5s`, `lock_timeout=2s` and
  `idle_in_transaction_session_timeout=10s`. The Hikari pool holds at most 5 connections and
  waits at most 3 s for one.

## Configuration

| Variable | Default | Notes |
|---|---|---|
| `CATALOG_DB_URL` | `jdbc:postgresql://127.0.0.1:5432/catalog` | |
| `CATALOG_DB_USER` | `catalog_app` | Owns the `catalog` database; not a superuser |
| `CATALOG_DB_PASSWORD` | none: startup fails with a clear message | Generated into `.env` by `scripts/init-env.*` |
| `CATALOG_CURRENCY` | `EUR` | Validated `[A-Z]{3}` |
| `SERVER_ADDRESS` / `SERVER_PORT` | `127.0.0.1` / `8081` | Loopback by default |
| `CATALOG_WARM_UP_BUDGET` | `20s` | Startup lookups before readiness (below); `0s` disables |

### Warm-up before readiness

A fresh process answered its first lookup in 1.1 s, and 20 concurrent first lookups in 3.4 to
4.0 s (Compose stack, one CPU), beyond the order service's 2 s read timeout. The first checkout
burst after a start then timed out and opened the order service's circuit breaker. Before the
service reports ready, `LookupWarmUp` now sends lookups for an unknown SKU to its own port (three
sequential, then rounds of eight concurrent), through the real filter chain and database. It is
bounded by the budget and never fails the start. Warm lookups take about 13 ms.

## Known limitations (milestone 2)

- **No authentication yet.** `/api/v1/admin/**` is reserved for the `catalog-admin` role, and
  OIDC enforcement arrives in milestone 9. Until then the service binds to loopback only and must
  not be exposed.
- No Redis cache yet (milestone 10).
- The application role owns its database and runs Flyway itself. A stricter setup would use a
  separate migration role.
