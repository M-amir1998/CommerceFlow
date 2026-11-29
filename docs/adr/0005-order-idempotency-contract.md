# ADR 0005: Idempotent order creation with a client key and a canonical request hash

- Status: accepted
- Date: 2026-11-29

## Context

`POST /api/v1/orders` is not naturally idempotent. A client whose request timed out cannot know
whether the order was created. Retrying without protection can create two orders, and with
them two charges. Retrying is exactly what well-behaved clients and proxies do.

## Decision

- The client sends an `Idempotency-Key` header (8-100 characters of `[A-Za-z0-9_-]`, typically a
  UUID) per **intended** order.
- **Scope:** `(authenticated customer, key)`. Keys of different customers never collide. The
  customer is the JWT subject, never a header or body field.
- **Same key and same canonical request** returns the original order, with
  `Idempotent-Replayed: true`, its original frozen prices, and no new catalog call.
- **Same key and a different request** returns 409 `IDEMPOTENCY_KEY_REUSED`. Nothing changes.
- **Canonical request:** SKUs upper-cased, duplicates merged and lines sorted, giving
  `v1|LAMP-1:1|MUG-1:2`, which is hashed with SHA-256. `[mug x1, MUG x1]` and `[MUG x2]` are the
  same request.
- **Storage:** only SHA-256 hashes of the key and of the request are stored, in
  `idempotency_record (customer_id, key_hash) PRIMARY KEY`. Logs show a 12-character hash prefix.
- **Race handling:** the key is claimed with `INSERT ... ON CONFLICT DO NOTHING` in the same
  transaction that inserts the order and its outbox message. A concurrent request with the same
  key waits on the unique index until the winner commits, inserts nothing, and then reads and
  returns the winner's order. No transaction ever continues after a failed statement. The
  record's foreign key to the order is `DEFERRABLE INITIALLY DEFERRED`, so the key can be claimed
  before the order row exists.
- **Failures before the claim** (validation errors, unavailable products, catalog outage) store
  nothing. The same key can be retried and will then create the order.
- **Retention:** records keep `expires_at = created_at + 24h` (configurable from 1 hour to 30
  days). Purging expired records comes with the operational jobs. After expiry a key may create a
  new order. This is documented API behaviour, not an accident.
- **Response:** always `202 Accepted` with `Location`, because the order completes asynchronously
  through the saga.

## Consequences

- At most one order per `(customer, key)`. `OrderIdempotencyIT` checks this with 10 concurrent
  identical requests, repeated 3 times.
- Clients must generate a fresh key per intended purchase. Reusing a key for a new basket
  returns 409, which surfaces the client bug instead of hiding it.
- The fingerprint excludes prices on purpose. A replay must not re-price an order the customer
  already submitted.
