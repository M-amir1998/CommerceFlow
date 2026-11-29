# ADR 0012: W3C trace context carried through the outbox

- Status: accepted
- Date: 2026-11-29

## Context

HTTP calls are traced automatically by Micrometer Tracing (OpenTelemetry bridge). Kafka messages
are not published inside the request: the outbox relay publishes them later, from a scheduler
thread with no current span. So each hop of the checkout started a new, unrelated trace. A
checkout spans six services and about ten messages, and without one trace it cannot be followed.

Alternatives: correlation ids only (already present, but no timing or causality); publishing
synchronously inside the request (gives up the outbox's guarantees); a change-data-capture
connector (an extra moving part for the same effect).

## Decision

- The outbox writer stores the current W3C `traceparent` in the message row (column
  `trace_parent`, added by an additive migration, with a database CHECK on the W3C format).
- The relay publishes inside a span whose parent is that stored context. The Kafka producer
  observation writes the header, and the consumer observation continues the trace.
- Only `traceparent` travels. Baggage is disabled and `tracestate` is not stored: no
  caller-supplied key-value data crosses the system.
- Spans are always created and context is always propagated (trace ids appear in every log
  line). Exporting needs an explicit OTLP endpoint. Boot only installs W3C propagation when
  export is enabled, so export stays enabled and only the exporter's endpoint is optional.

## Consequences

- One checkout is one trace: 61 spans across 6 services for a compensated order, recorded in
  docs/observability/evidence.md. The traces also showed where the time goes (the relays' 0.5 s
  polling).
- Rows written before the migration, or without a current span, simply start a new trace.
- The gateway accepts a client's `traceparent` like any OpenTelemetry server, so a client can
  pick its own trace id and force sampling. Acceptable locally. A public deployment would reset
  inbound context at the edge.
