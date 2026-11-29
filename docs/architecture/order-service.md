# Order service

Owns orders, their frozen prices, the idempotency records of `POST /orders` and, from milestone
8, the checkout saga. Idempotency rules: [ADR 0005](../adr/0005-order-idempotency-contract.md).

> Status (milestone 4): order placement, queries, the state model and the outbox write are
> implemented and tested. Nothing consumes the outbox yet, so orders stay PENDING until the saga
> lands (milestones 5-8).

## Placing an order

```mermaid
sequenceDiagram
  participant C as Customer (JWT)
  participant O as Order service
  participant P as Product service
  participant DB as orders DB
  C->>O: POST /api/v1/orders, Idempotency-Key, {items}
  O->>O: canonicalize items, hash request and key
  O->>DB: known (customer, key)?
  alt known
    O-->>C: 202 same order (replayed) or 409 (different request)
  else new
    O->>P: GET /api/v1/products/lookup?skus=... (1 s connect, 2 s read; no DB tx open)
    P-->>O: price, version, status per SKU
    O->>DB: BEGIN; claim key ON CONFLICT DO NOTHING; INSERT order + lines; INSERT outbox OrderPlaced; COMMIT
    O-->>C: 202 Accepted, Location: /api/v1/orders/{id}
  end
```

- **Prices are frozen** into `order_line.unit_price_minor` together with the catalog `version`
  they came from. The total is computed by the service. The request has no price or total field,
  and unknown JSON fields are rejected, so a client cannot inject either.
- **One currency.** A product priced in another currency is "unavailable" (422).
- **Unknown or inactive products** give 422 `PRODUCTS_UNAVAILABLE` with the SKU list, and no
  order is created.
- **Catalog down or slow** gives 503 `CATALOG_UNAVAILABLE` within the timeout budget (at most
  1 s connect plus 2 s read), with `Retry-After` in seconds (the breaker's open period while it is
  open, otherwise 1). No order is created and the key is not consumed. The catalog call is
  not retried internally, because the client's request is itself safely retryable. A circuit
  breaker fails lookups fast once the catalog keeps failing, and a bulkhead caps concurrent
  lookups at 16, so a slow catalog cannot occupy every request thread. Both answer with the same
  503 (see [resilience.md](resilience.md)).
- **Atomicity:** the order and its `OrderPlaced` outbox message commit together or not at all.
  Publishing to Kafka (milestone 6) can therefore never miss an order, or announce one that was
  rolled back.

## State model

States and allowed transitions are defined in
[`OrderState`](../../services/order-service/src/main/java/io/github/mamir1998/commerceflow/order/domain/OrderState.java)
and unit-tested cell by cell. Planned order of effects: reserve stock, authorize payment, commit
stock, capture, confirm. Rules encoded in the table:

- Once payment may have been authorized (AUTHORIZING and later), the only way to fail is through
  COMPENSATING. An authorization can never be left behind a FAILED order.
- CONFIRMED, FAILED and CANCELLED are terminal. MANUAL_REVIEW is not: an operator resolves it.

## Queries and authorization

| Route | Who | Notes |
|---|---|---|
| `POST /api/v1/orders` | role `customer` | 202; `Idempotent-Replayed` header |
| `GET /api/v1/orders/{id}` | the owning customer, or `operations-admin` | A non-owner gets **404**, not 403, so order ids cannot be probed. Admin reads are logged. |
| `GET /api/v1/orders?limit=&cursor=` | role `customer` (own orders only) | Keyset pagination on `(created_at, id)`, newest first; `nextCursor` is opaque; `limit` is 1-100 |

Security (`SecurityConfig`): OAuth2 resource server. Signature, issuer, expiry and audience
(`commerceflow-api`) are validated, and roles come from Keycloak `realm_access.roles`. The service
is stateless, CSRF is off (bearer tokens, no cookies), and no CORS origins are allowed. Only
health probes and the OpenAPI document are anonymous, and everything unlisted is denied. The
issuer's keys are fetched lazily, so the service starts without the identity provider. Keycloak
itself is configured in milestone 9. Tests use Spring Security's JWT test support.

## Data model

| Table | Purpose |
|---|---|
| `customer_order` | id, customer (JWT `sub`), state, currency, total, version, timestamps. Index `(customer_id, created_at DESC, id DESC)` for history |
| `order_line` | frozen unit price and catalog version; `CHECK line_total = unit_price * quantity` |
| `idempotency_record` | `(customer_id, key_hash)` PK, request hash, order id (deferred FK), expiry |
| `outbox_message` | event id, aggregate, type and schema version, topic and key, JSONB payload, correlation and causation ids, relay status, attempts and lease fields |

## Configuration

| Variable | Default | |
|---|---|---|
| `ORDERS_DB_URL` / `ORDERS_DB_USER` / `ORDERS_DB_PASSWORD` | `.../orders` / `orders_app` / none (fail-fast) | |
| `CATALOG_BASE_URL` | `http://127.0.0.1:8081` | product-service |
| `OIDC_ISSUER_URI` | `http://127.0.0.1:8180/realms/commerceflow` | Keycloak realm (milestone 9) |
| `OIDC_AUDIENCE` | `commerceflow-api` | required `aud` |
| `ORDERS_CURRENCY` | `EUR` | |
| `SERVER_PORT` | 8082 | loopback bind |
