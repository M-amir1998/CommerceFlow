# Observability

Three signals, each with one job:

| Signal | Tooling | Answers |
|---|---|---|
| Metrics | Micrometer, a Prometheus endpoint per service, Prometheus, Grafana | Is it healthy? How much, how fast, how many waiting? |
| Traces | Micrometer Tracing with the OpenTelemetry bridge, OTLP, Jaeger | Where did one checkout spend its time, across which services? |
| Logs | Logback, structured JSON (ECS) in containers, with trace and span ids | What exactly happened to this order or request? |

Correlation ids (order id, request id, trace id) belong in logs and traces, **never in metric
labels**. Every metric label has a small, fixed set of values.

## Running it

```bash
scripts/observe.sh        # full stack plus Prometheus, Grafana and Jaeger (about 0.5 GiB extra, measured)
scripts/demo.sh           # traffic: one order through the gateway
```

Grafana: http://127.0.0.1:3000 (anonymous viewer). Prometheus: http://127.0.0.1:9090. Jaeger:
http://127.0.0.1:16686. Everything binds to loopback and keeps little data: Prometheus 24 h or
512 MB, Jaeger in memory. Without the overlay, services still create spans and propagate trace
context (trace ids appear in logs), but export nothing.

## Metrics catalog (custom metrics; Prometheus names)

| Metric | Type | Labels | Service | Meaning |
|---|---|---|---|---|
| `http_server_requests_seconds` | histogram | `uri` (template), `method`, `status`, `outcome` | all | RED per endpoint (Spring) |
| `gateway_ratelimit_decisions_total` | counter | `policy`, `result` | gateway | allowed, limited (429), degraded_allowed, degraded_rejected (503) |
| `saga_transitions_total` | counter | `to` (state) | order | Funnel and outcomes (`to` = CONFIRMED, FAILED, MANUAL_REVIEW...) |
| `saga_active` | gauge | `state` (6 running states) | order | Orders per running saga state |
| `saga_oldest_active_age_seconds` | gauge | none | order | Age of the oldest running saga (stuck orders) |
| `orders_manual_review` | gauge | none | order | Orders waiting for an operator |
| `outbox_pending`, `outbox_failed` | gauge | none (`job` from Prometheus) | inventory, order, payment | Unpublished and permanently failed messages |
| `outbox_oldest_pending_age_seconds` | gauge | none | same | Publishing lag |
| `outbox_published_total`, `outbox_publish_failures_total` | counter | none | same | Relay throughput and failed attempts |
| `inbox_duplicates_total` | counter | none | consumers | Redeliveries absorbed by the inbox |
| `messaging_dead_lettered_total` | counter | `topic` (source topic) | consumers | Messages sent to a DLQ |
| `payments_outcomes_total` | counter | `kind`, `status` | payment | Business results (DECLINED is a legitimate answer, not an error) |
| `payments_unknown_total`, `payments_reconciled_total`, `payments_escalated_total` | counter | `kind` | payment | Ambiguous provider calls and their resolution |
| `payments_reconciliation_backlog`, `payments_pending` | gauge | none | payment | Unresolved operations |
| `inventory_reservations_expired_total` | counter | none | inventory | The safety net returned stock |
| `catalog_cache_requests_total`, `catalog_cache_evictions_total` | counter | `result` | product | Cache hit, miss, error, bypass and corrupt |
| `notifications_sent_total`, `notifications_duplicates_total`, `notifications_ignored_total` | counter | none | notification | Delivery to the fake sink |
| `resilience4j_circuitbreaker_state`, `resilience4j_bulkhead_*` | gauge | `name`, `state` | order, product | Breaker and bulkhead state |

Plus the standard JVM, process, HikariCP, Tomcat and Kafka client metrics (including
`kafka_consumer_fetch_manager_records_lag_max`). Gauges that need a database query (saga,
outbox, payment backlogs) are refreshed by a scheduled job every few seconds, never by a scrape.

## Tracing across Kafka

HTTP calls are traced automatically, including the token check at the gateway and the catalog
lookup from the order service. Kafka needs one extra step, because the outbox relay publishes
later, from a scheduler thread with no request around it:

1. `OutboxWriter` stores the current W3C `traceparent` in the outbox row (column `trace_parent`,
   checked against the W3C format by a database constraint).
2. `OutboxRelay` publishes inside a span whose parent is that stored context. The Kafka producer
   observation then writes the `traceparent` header.
3. The consumer observation in the next service continues the trace. Its outbox writes store the
   new context, and so on.

Trust: only `traceparent` is propagated. Baggage is disabled, so no caller-supplied key-value
pairs travel through the system. The format is validated before the context is stored or used.
A limitation: the gateway accepts a client's `traceparent` like any OpenTelemetry server would,
so a client can choose the trace id (and, with a sampled flag, force sampling) of its own
requests. Sampling is 100% locally (`TRACING_SAMPLING_PROBABILITY`).

Evidence: `TracePropagationTest` (real OpenTelemetry bridge: the relay span is a child of the
request span; malformed, upper-case, zero-id and baggage-suffixed values are rejected) and
`ObservabilityIT` (order-service, real broker: the record published by the relay on another thread
carries a `traceparent` with the trace id of the placing request, and no `baggage` header).

## Logs

Locally (IDE, tests) logs are plain text. In containers, `LOGGING_STRUCTURED_FORMAT_CONSOLE=ecs`
switches to one JSON object per line (ECS), with `traceId` and `spanId` from the tracing context. What is never logged:
tokens, secrets, request bodies and payment data. Exception messages that could contain hosts
are reduced to class names at the gateway. Docker's default json-file driver rotates per
container under Docker Desktop's settings; no log shipping is set up locally.

## Further reading

- [Runbooks](runbooks.md), one per alert in `deployment/observability/prometheus/alerts.yml`
- [SLOs](slo.md): definitions and the measurement plan
- [Captured evidence](evidence.md): real traces and dashboard screenshots from one run
