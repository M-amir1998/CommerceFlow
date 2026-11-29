# Runbooks

One section per alert in `deployment/observability/prometheus/alerts.yml`. Thresholds there are
**demo values** for a laptop stack, chosen so a drill triggers them within minutes.

General first steps: open the Grafana dashboard named in the section, find an affected order id
in the logs (`docker compose logs <service> | grep <order id>`), and open its trace in Jaeger.
Admin APIs need an operator token (`catalog-admin`, `inventory-admin` or `operations-admin`).

## Stuck orders

`StuckOrders`: the oldest running saga is older than 3 minutes.

1. Dashboard "saga and backlogs": which `saga_active{state}` holds the old order?
2. `GET /api/v1/admin/orders/{id}/saga` (order-service) shows the state, step deadline and
   attempts.
3. Typical causes, by state:
   - RESERVING: inventory-service down or its consumer stopped. Check the inventory
     health and the `ConsumerLag` alert.
   - AUTHORIZING or CAPTURING: payment-service down, or an unknown provider outcome under
     reconciliation (`payments_reconciliation_backlog`).
   - Any state: order-service relay blocked (`OutboxMessagesFailed`) or Kafka down.
4. The saga deadline worker retries the step, then compensates or moves the order to
   MANUAL_REVIEW. Do not edit order rows by hand.

## Manual review

`OrdersAwaitingManualReview`: an operator has to decide (for example, a capture outcome stayed
unknown). Look at the saga audit and the payment ledger
(`GET /api/v1/admin/payments/{orderId}`). There is no automated resolution by design.

## Checkout errors

`CheckoutErrorRate`: more than 5% of order placements answer 5xx.

1. Dashboard "API (RED)": is it order-service only, or also the gateway?
2. 503 with `CATALOG_UNAVAILABLE`: the catalog is down or slow, or the catalog circuit breaker is
   open (`resilience4j_circuitbreaker_state{name="catalog"}`). The fix is the catalog. Clients
   retry with the same Idempotency-Key.
3. 500: look up the request id from the response (`X-Request-Id`) in the order-service logs.
4. Declines (FAILED orders), 422 and 429 are not counted here.

## Outbox backlog

`OutboxBacklogAge`: a service has not published for more than 60 s.

1. Is Kafka healthy? `docker compose ps kafka`. Publishing resumes by itself when the broker
   returns. The relay retries with backoff, and nothing is lost.
2. Relay warnings in the service log (`Outbox message ... not published`).
3. The backlog drains in order per aggregate. Watch `outbox_oldest_pending_age_seconds` fall.

## Outbox failed

`OutboxMessagesFailed`: a message failed permanently (too large, unserializable, unknown topic,
not authorized). It blocks later messages of the same aggregate (ordering).

1. The service log has `failed permanently` with the message id and type.
2. This is a bug or a configuration error (for example a missing topic), not a transient fault.
   Fix the cause, then reset the row to PENDING through a reviewed operation.

## Dead letters

`MessagesDeadLettered`: a consumer sent messages to `<topic>.dlq` (poison message, or an
unexpected error after 3 retries).

1. Inspect the DLQ record headers (original topic, offset, exception class) with
   `kafka-console-consumer` inside the kafka container.
2. A poison message is a contract problem: fix the producer. An unexpected error is a bug: fix
   the consumer, then redrive with `tools/dlq-redrive` (see [dlq-redrive.md](../operations/dlq-redrive.md)).

## Consumer lag

`ConsumerLag`: a consumer is more than 1000 records behind for 5 minutes. Check the service
health, the database pool (`hikaricp_connections_pending`), and whether the consumer is retrying a
database outage (it then waits by design and catches up afterwards).

## Payment reconciliation

`PaymentReconciliationBacklog`: operations with an unknown provider outcome persist for 5
minutes. The reconciler asks the (simulated) provider with exponential backoff and escalates to
manual review after 5 attempts. Check payment-service logs for `will reconcile` and
`escalated`.

---

# Operational runbooks (dependencies and operations)

Each entry follows the same structure: symptoms, detection, safe inspection, action,
verification, and what not to do. The rule for all of them: **never update order, stock or
payment rows by hand.** Repairs go through the services (deadline worker, reconciler, admin APIs)
or a reviewed, audited operation.

## Kafka unavailable

- **Symptoms:** orders are accepted (202) but stay in RESERVING. Relay warnings
  `not published ... retry at`; producer `Expiring N record(s)`.
- **Detection:** `OutboxBacklogAge`, `ConsumerLag`, `outbox_pending` rising on the saga dashboard.
- **Inspect:** `docker compose ps kafka`, the broker log, and `outbox_oldest_pending_age_seconds`
  per service.
- **Action:** restore the broker. Nothing to replay by hand: the outbox keeps every message
  and the relays retry with capped backoff.
- **Verify:** the outbox drains to 0 and the orders reach terminal states. Measured: a 10 s freeze
  drained in about 4 s (drill), and a 30 s freeze under load drained in about 200 s, with every
  order terminal 533 s after recovery (benchmark).
- **Do not:** delete outbox rows, or republish from logs.

## Redis unavailable

- **Symptoms:** product pages are slower; new orders get **503** at the gateway (order writes
  fail closed); reads still work.
- **Detection:** `gateway_ratelimit_decisions_total{result="degraded_rejected"}`,
  `catalog_cache_requests_total{result="bypass"}`, and the circuit breaker state on the runtime
  dashboard.
- **Action:** restore Redis. Nothing to rebuild: it holds only a cache and rate buckets.
- **Verify:** decisions return to `allowed`, and the cache breaker closes (logged transition).
- **Do not:** switch order writes to fail open during an incident without a decision. That
  removes the protection on the expensive path.

## PostgreSQL unavailable or recovering

- **Symptoms:** HTTP 500 or 503 within about 5 to 10 s (pool or socket timeout), never a hang.
  Consumers pause and retry every 5 s; no dead letters for this cause.
- **Inspect:** `docker compose ps postgres`, `pg_isready`, and `hikaricp_connections_pending`.
- **Action:** restore the database. Services reconnect by themselves (Hikari). If the volume was
  restored from a backup, expect some orders to be re-driven by deadlines: a restore loses work
  after the backup point, and the saga does not invent it.
- **Verify:** a new order through `scripts/demo.sh`, and the backlog dashboards back to 0.
- **Do not:** run migrations by hand against a recovering database. Services migrate (Flyway)
  on start.

## Outbox growing

- **Symptoms:** `outbox_pending` rises steadily while Kafka is healthy.
- **Inspect:** relay warnings in the service log. Statement timeouts on the claim query were the
  cause of the stall found by the load test; that query has since been rewritten and tested
  against a 12,000-message backlog. `outbox_failed > 0` means a blocked aggregate (see "Outbox
  failed").
- **Action:** if CPU is saturated (Prometheus `process_cpu_usage` at the limit), the pipeline
  is simply slower than intake: reduce intake (gateway rate limit) or add capacity.
- **Do not:** raise the statement timeout to hide a slow query. Run `EXPLAIN (ANALYZE, BUFFERS)`
  first (tutorials, section 7).

## Rate limiting (429 or 503 at the gateway)

- **429** is expected behavior: a client exceeded its bucket. `Retry-After` says when to try
  again.
- **503 on order writes** with `degraded_rejected` means the limiter could not reach Redis within
  its deadline (see "Redis unavailable"). If Redis is healthy but the gateway's CPU is saturated,
  the deadline (`GATEWAY_RL_REDIS_TIMEOUT`, 500 ms) may be too tight for that capacity.
- **Do not:** disable rate limiting to make a test pass. The load studies raise limits
  explicitly, for the run only.

## Resource exhaustion

- **Symptoms:** latency grows. 503 "Too many concurrent catalog lookups" (bulkhead), Hikari
  pending > 0, Tomcat busy threads at 50, or a container restarting with `OOMKilled`.
- **Inspect:** the runtime dashboard; `docker stats`; `docker inspect <container> --format '{{.State.OOMKilled}}'`.
- **Action:** find the saturated resource first. The load study found order-service CPU (one
  core) to be the limit. Raise the limit or add replicas, and adjust the bounds together
  (ADR 0010).
- **Do not:** raise only the thread count. A bigger queue in front of the same 5 connections
  makes latency worse.

## Migration failure on startup

- **Symptoms:** a service exits at startup with a Flyway error. The other services keep running.
- **Inspect:** the service log (`docker compose logs <service>`), and the `flyway_schema_history`
  table (read-only).
- **Action:** fix the migration in a new version file. Never edit an applied migration (its
  checksum would mismatch). A failed, non-transactional migration may need a manual
  `flyway repair` after the partial change is cleaned up, in a reviewed operation with a backup.
- **Do not:** run `flyway clean` (it drops everything), or skip validation.

## Local reset

```bash
scripts/reset.sh          # dry run: lists this project's volumes
scripts/reset.sh --yes    # stops the stack and deletes only commerceflow_* volumes
```

`.env` is kept, so passwords stay the same. After a reset, Compose recreates the databases with
the init script, and the services migrate on start. Other projects' Docker volumes and images are
never touched.
