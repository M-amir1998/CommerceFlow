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
