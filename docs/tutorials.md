# Tutorials: changing and investigating CommerceFlow

Hands-on walkthroughs for the most common changes and investigations. Each one names the files
to touch and the test that proves the change. They assume the [quick start](../README.md#quick-start)
works on your machine.

## 1. Add a catalog filter (for example `maxNameLength`)

The public list endpoint accepts only allowlisted parameters, and the SQL is built from fixed
fragments, never from input.

1. Extend the request value object: `ProductSearch`
   (`services/product-service/src/main/java/.../product/application/ProductSearch.java`). Add a
   record component, validate it in `fromRequest(...)`, and throw `InvalidQueryException` for
   out-of-range values. A record's compact constructor is the place for invariants.
2. Accept the query parameter in `ProductController.list(...)`
   (`adapter/in/web/ProductController.java`) and pass it to `ProductSearch.fromRequest`.
3. Add the SQL fragment in `PostgresProductStore.search(...)`
   (`adapter/out/persistence/PostgresProductStore.java`). Follow the existing pattern: append a
   constant `AND ... :param` and put the value into the parameter map. Never concatenate the
   value into SQL.
4. Tests: a unit case in `ProductSearchTest` (validation), a web case in `ProductWebTest` (400 for
   bad input), and an integration case in `ProductPersistenceIT` (the filter actually filters).
5. Update the OpenAPI contract: `OpenApiContractIT` fails and tells you to regenerate
   `contracts/openapi/product-service.json`.

## 2. See the stock lock behavior yourself

ADR [0004](adr/0004-stock-locking-strategy.md) explains the strategy. To watch it:

```sql
-- psql session A (docker compose exec postgres psql -U cf_admin -d inventory)
BEGIN;
SELECT * FROM stock_item WHERE sku = 'DEMO-MUG' FOR UPDATE;   -- holds the row lock

-- psql session B
SET lock_timeout = '3s';
UPDATE stock_item SET reserved = reserved + 1 WHERE sku = 'DEMO-MUG';  -- waits, then errors after 3 s
```

Session B waits for A's lock and gives up after the timeout. Inside the service,
`lock_timeout=2000` makes contended reservations fail fast with a retryable error, retried up
to 3 times (`TransientRetry`). `UnsafeReadThenWriteBaselineIT` shows what happens without the
lock: five buyers are each told they got the last unit.

## 3. Add an order state transition

States and allowed transitions live in one table: `OrderState.ALLOWED`
(`services/order-service/src/main/java/.../order/domain/OrderState.java`). The saga's decisions
are pure functions in `CheckoutSaga` (`application/saga/CheckoutSaga.java`), and
`SagaCoordinator` applies them in one transaction.

1. Add the state and its allowed transitions to `OrderState`, then extend the database CHECK
   constraint with a new Flyway migration (`V5__...sql`, additive only).
2. Add the decision in `CheckoutSaga` (which fact leads to the new state, which commands it
   emits).
3. Tests: `OrderDomainTest` (the transition table), `CheckoutSagaTest` or
   `CheckoutSagaCompensationTest` (decisions), `SagaCoordinatorIT` (persistence and outbox),
   and, if it changes an outcome, a scenario in `CheckoutEndToEndIT`.
4. Metrics and alerts need nothing new for a new state: `saga_transitions_total{to}` and
   `saga_active{state}` pick it up. Add the state to `SagaBacklogMetrics.RUNNING` if it is a
   running state.

## 4. Add a field to an event without breaking consumers

Contracts are records in `contracts/events` with JSON Schemas under
`src/main/resources/schemas/v1`, and one example per message in `contracts/examples`.

1. **Additive and optional:** add the record component, and make consumers treat it as optional.
   Readers are tolerant: unknown fields are ignored, so old consumers keep working.
2. Add it to the v1 schema as an optional property, and update the example. The contract tests
   validate every example against its schema.
3. Deploy consumers first if they need the field, producers first otherwise. A breaking change
   (renamed field, new meaning) needs a new `schemaVersion` and a period in which both versions
   are understood. Consumers reject a newer version they do not know (poison, to the DLQ) rather
   than misread it.

## 5. Reproduce duplicate message handling

Every consumer records `(consumer, eventId)` in its inbox in the same transaction as the effect.
To watch a duplicate being absorbed:

```bash
./mvnw -Pintegration -pl services/inventory-service verify -Dit.test=InventoryMessagingIT
```

`redeliveryAfterCommitBeforeAckIsAbsorbedByTheInbox` crashes the consumer after its commit but
before the offset is acknowledged, so Kafka delivers the same record again. The second delivery
increments `inbox_duplicates_total` and changes nothing. In a running stack the same counter
shows on the "Checkout funnel" dashboard. The DLQ redrive tool keeps event ids, so a redriven
message that was already processed is absorbed the same way.

## 6. Debug a stuck order

Symptom: an order stays in RESERVING, AUTHORIZING, COMMITTING_STOCK or CAPTURING. The
`StuckOrders` alert fires after 3 minutes. Steps (the [runbook](observability/runbooks.md#stuck-orders)
has the full list):

1. Find the order's trace: every log line carries `traceId`
   (`docker compose logs order-service | grep <order id>`). Open the trace in Jaeger
   (`scripts/observe.sh`). The last span shows which service received the last message.
2. Ask the saga: `GET /api/v1/admin/orders/{id}/saga` (operations-admin token) shows the state,
   the step deadline and the attempts.
3. Check the next hop: is the service up and is its consumer lagging (`ConsumerLag`)? Are
   outbox messages piling up (`outbox_oldest_pending_age_seconds`)?
4. Do not update rows by hand. The deadline worker re-sends the step, then compensates or moves
   the order to MANUAL_REVIEW. Fix the cause (restart, broker), and the saga continues.

## 7. Inspect a query plan

```bash
scripts/catalog-query-plans.sh 200000 5     # synthetic catalog, EXPLAIN (ANALYZE, BUFFERS), before/after indexes
```

For any other query, use `EXPLAIN (ANALYZE, BUFFERS)` inside a transaction that you roll back
if it writes. Read "Rows Removed by Filter" and the buffer counts first. The outbox claim regression
([checkout-load.md](benchmarks/checkout-load.md), finding 1) was found exactly this way: about
96 million rows were removed by a join filter in a query that should touch 12,000.

## 8. Run a load test

```bash
scripts/observe.sh                              # stack plus Prometheus
python benchmarks/run_benchmarks.py             # smoke profile, about 4 minutes
python benchmarks/summarize.py results/<run-id> --plots
```

Before trusting a number, check that the run was warm and quiet (the orchestrator does both),
that the images were built clean, and that the invariants passed. Compare runs to see the
variability instead of quoting one.

## 9. Roll back a deployment safely

- **Application only** (no new migration since the previous version): redeploy the previous
  image tag (`helm upgrade --set global.image.tag=<previous sha>`). Rolling updates keep the old
  pods until the new ones are ready (`maxUnavailable: 0`).
- **With a migration:** migrations are additive (expand), so the previous version still runs
  against the new schema. Roll back the application, not the schema. Flyway has no automatic
  down migrations here on purpose: a destructive change (contract) ships in a later release,
  once no running version needs the old shape, and only after a backup.
- **Events:** a new event field is optional (tutorial 4), so older consumers keep working
  during the rollback.

## Java and Spring fundamentals used throughout

| Concept | Where to look |
|---|---|
| Records as immutable values with validating compact constructors | `Money`, `Sku`, the event records in `contracts/events` |
| Interfaces as ports (dependency inversion) | `ProductStore`, `CatalogPort`, `ProductCache`. Adapters implement them, ArchUnit enforces the direction |
| Dependency injection through constructors (no field injection) | every `@Service` and `@Configuration` class |
| Transactions: one use case per `@Transactional` method, no I/O inside | `ProductCatalogService`, `SagaCoordinator`. The outbox exists because Kafka is not part of the transaction |
| Concurrency: stateless singletons, database locks instead of JVM locks | ADR 0004. `ReservationConcurrencyIT` runs several threads against one SKU |
| Exceptions: domain exceptions mapped to RFC 9457 problems in one place | `ApiExceptionHandler` per service |
| `equals` and `hashCode`: value semantics from records, identity for entities | `Money` (record) vs `Product` (id-based) |
| JVM memory in containers | `MaxRAMPercentage=60` in the Dockerfile, and the measured heap per service in local-stack.md |
