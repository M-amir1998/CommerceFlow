# Service level objectives (definitions)

> These are **objectives and measurement definitions**, not achieved results. A single laptop with
> synthetic traffic cannot show that a production SLO is met. Milestone 14 measures them under a
> stated synthetic load and reports the numbers next to these targets, met or not.

## Checkout acceptance latency

| | |
|---|---|
| SLI | Share of valid `POST /api/v1/orders` through the gateway, answered 202 within 500 ms, measured at the client (k6) |
| Valid | Authenticated, well-formed, products exist and are active, not rate limited. 4xx answers and 429 are excluded (client errors, not service failures) |
| Objective | 99% of valid requests within 500 ms (p99 <= 500 ms), over the test window |
| Also reported | p50 and p95 from `http_server_requests_seconds` at order-service and gateway |

## Checkout outcome

| | |
|---|---|
| SLI | Share of accepted orders that reach a terminal state (CONFIRMED, FAILED or MANUAL_REVIEW) within 60 s |
| Objective | 99.9% within 60 s, with all dependencies healthy |
| Reported separately | Infrastructure failures (orders FAILED because a dependency was down or timed out) versus legitimate business outcomes (insufficient stock, payment declined). Both are counted, and only the first counts against the service |
| Never acceptable | A CONFIRMED order without a captured payment and committed stock, or an order captured twice. These are invariants checked by tests, not SLOs with an error budget |

## Error budget policy (as practiced in this repository)

A missed objective in a measured run is reported as missed, with the measured values. The run is
not repeated until it passes. Changes that worsen a measured SLI are reverted or explained.

## Where the numbers come from

| SLI | Source |
|---|---|
| Acceptance latency | k6 client-side timings (milestone 14); Prometheus `http_server_requests_seconds_bucket` for the server side |
| Outcome time | `saga_transitions_total{to}` together with order timestamps from the admin API; `saga_oldest_active_age_seconds` as the live signal |
| Infrastructure versus business failures | `payments_outcomes_total{status="DECLINED"}` (business) versus 5xx, `outbox_publish_failures_total` and dead letters (infrastructure) |
