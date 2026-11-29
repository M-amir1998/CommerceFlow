# Observability evidence (one recorded run)

Recorded on 2026-11-29 between 12:55 and 13:05 UTC. The full Compose stack ran with the
observability overlay (`scripts/observe.sh`, 13 long-running containers) on the laptop described in
[local-stack.md](../development/local-stack.md). Traffic: `scripts/demo/Demo.java`, eleven
checkouts after the last order-service restart, three of them with a rejected capture
(`compensation` scenario). Everything below comes from that run. Nothing was drawn or edited.

## Trace of a compensated checkout

Jaeger, trace `ffd36659e1d163fc13664a82da3690a1`: **61 spans, 6 services, depth 39, 4.7 s**
from the gateway receiving the POST to the notification worker recording `ORDER_FAILED`.

![Compensation trace in Jaeger](img/jaeger-compensation-trace.png)

The same trace as a tree, taken from the Jaeger v3 API (security filter spans omitted for
brevity; offsets from the first span):

```text
api-gateway: http post  (+0 ms, 57.8 ms)
  api-gateway: evalsha  (+5 ms, 1.8 ms)                              <- Redis token bucket
  api-gateway: HTTP POST  (+8 ms, 46.4 ms)
    order-service: http post /api/v1/orders  (+12 ms, 43.7 ms)       <- 202 to the client
      order-service: http get  (+21 ms, 17.7 ms)
        product-service: http get /api/v1/products/lookup  (+26 ms, 8.0 ms)
      order-service: outbox publish OrderPlaced  (+474 ms)
        order-service: order.events send -> notification-worker: order.events process
      order-service: outbox publish ReserveInventory  (+993 ms)
        inventory.commands send -> inventory-service: inventory.commands process (48.0 ms)
          outbox publish InventoryReserved -> order-service: inventory.events process
            outbox publish AuthorizePayment -> payment-service: payment.commands process
              outbox publish PaymentAuthorized -> order-service: payment.events process
                outbox publish CommitInventory -> inventory-service (commit, 63.1 ms)
                  outbox publish InventoryCommitted -> order-service
                    outbox publish CapturePayment -> payment-service: capture REJECTED
                      outbox publish PaymentOperationFailed -> order-service: COMPENSATING
                        outbox publish ReverseInventory -> inventory-service (reverse)
                          outbox publish InventoryReversed -> order-service
                        outbox publish VoidPayment -> payment-service (void)
                          outbox publish PaymentVoided -> order-service: FAILED
                            outbox publish OrderFailed -> notification-worker  (+4695 ms)
```

A confirmed checkout (trace `a77a3ba2bf2d6eca3445fd3fc9715b14`) has the same shape up to
CapturePayment, then PaymentCaptured, OrderConfirmed and the notification: 49 spans, 6 services,
5.0 s. It was the first order after the order-service restart, so its synchronous part took 798 ms
(class loading and JIT) instead of about 44 ms.

**What the trace shows:** the synchronous request (gateway to 202) takes about 45 to 60 ms once
the JVMs are warm. Each asynchronous step does 10 to 60 ms of work. Almost all of the 4.7 s is
the **outbox relays' 0.5 s polling interval**: the gaps between one service's `process` span and
its next `outbox publish` are about 400 to 500 ms, roughly nine times along the chain. That is
the price of the polling outbox (ADR 0007), and it is the first thing to tune if outcome latency
matters (shorter interval, or a wake-up after commit). It does not affect the 202 latency.

## Dashboards

Screenshots of the provisioned dashboards, taken with headless Chrome from Grafana during the
same run (last 25 minutes).

| Dashboard | What it showed |
|---|---|
| ![Checkout](img/cf-checkout.png) | 8 CONFIRMED and 3 FAILED since the order-service restart (exact counters). Payment outcomes: AUTHORIZE SUCCEEDED 13, CAPTURE SUCCEEDED 9, CAPTURE FAILED 4, VOID SUCCEEDED 4 since the payment-service start. Rejected captures are counted as business outcomes, not errors |
| ![API RED](img/cf-api-red.png) | Request rate per service, zero 5xx, p95 latency (with warm-up spikes after restarts), 4xx from the demo's repeated product creation (409 by design), rate-limit decisions per policy |
| ![Saga and backlogs](img/cf-saga-backlog.png) | Short-lived running sagas, outbox pending at 0 and its age at 0 s, no failed outbox rows, no dead letters, no manual review, consumer lag 0, relay throughput |
| ![Inventory, payments, cache](img/cf-inventory-payments.png) | Payment outcomes over time, no unknown outcomes or escalations, cache results |
| ![Runtime](img/cf-runtime.png) | Heap, CPU, Hikari connections (well below the pool size of 5), Tomcat busy threads, circuit breakers closed |

## Defects this run found (and fixed)

1. **No trace context crossed services when export was off.** Boot installs W3C propagation only
   when tracing export is enabled, so the first configuration (export disabled by default) had
   no `traceparent` on HTTP or Kafka. Now export stays enabled, and only the exporter needs an
   endpoint. `ObservabilityIT` guards it.
2. **The catalog call was missing from traces.** The order service built its `RestClient` without
   the observation registry. It now records a client span and `http.client.requests`.
3. **The first rate-limit decision after a gateway start failed open.** Connecting to Redis took
   longer than the 200 ms deadline. The same delay on an order write would have caused a 503
   (fail closed). The gateway now opens the connection at startup. Verified after a redeploy:
   0 degraded decisions.
4. **The Grafana Jaeger data source fails with Jaeger 2.23**, which only serves its v3 API.
   Removed. Traces are viewed in the Jaeger UI.

## Logs

A container log line (order-service, ECS JSON), with the trace id of the trace above:

```json
{"@timestamp":"2026-11-29T12:56:59.753957712Z","log":{"level":"INFO","logger":"io.github.mamir1998.commerceflow.order.application.saga.SagaCoordinator"},"service":{"name":"order-service","version":"0.1.0-SNAPSHOT"},"message":"Order ee82b4e9-5397-4f3b-9e7b-b57c483a0159 saga COMPENSATING -> FAILED (compensation complete), emitted [PUBLISH_ORDER_FAILED]","traceId":"ffd36659e1d163fc13664a82da3690a1","spanId":"c04fe282b1bdf4fc","ecs":{"version":"8.11"}}
```

(The `process` field is omitted here for width.) Trace and span ids appear as `traceId` and
`spanId`, the MDC names Micrometer Tracing uses.

## Not shown here

- Alerts firing. The rules load and evaluate (`promtool`: 8 rules, Prometheus healthy), but no
  alert fired in this run because nothing was broken. Milestone 13's drills trigger them.
- Behaviour under load. Milestone 14.
