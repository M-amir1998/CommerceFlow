# ADR 0006: Kafka with at-least-once delivery and idempotent business effects

- Status: accepted
- Date: 2026-11-29

## Context

Services coordinate checkout through Kafka. Every state change lives in a PostgreSQL database,
and payments go to an external-style provider. Kafka's idempotent producer and its transactions
give exactly-once semantics only for Kafka-to-Kafka processing
(https://kafka.apache.org/design/). They cannot make a PostgreSQL commit, a Kafka publish and a
provider call atomic together. A design that relies on "exactly-once" across these systems would
be wrong exactly when it matters: on crashes between steps.

## Decision

- **Delivery is at-least-once.** Producers use `acks=all` and `enable.idempotence=true`, which
  prevents duplicates from producer retries within one producer session. A message is marked as
  published only after the broker acknowledges it. A crash between publishing and recording that
  fact produces a duplicate, and that is expected.
- **Processing is idempotent.** Every consumer records `(consumer, eventId)` in an inbox table in
  the same transaction as its business change (milestone 6). Commands also carry business
  operation keys: the order id for inventory, the `operationId` for payments. A redelivered,
  replayed or stale command produces the stored answer instead of a second effect.
- **Offsets are committed only after the local transaction commits.** A crash after the commit
  but before the offset commit leads to redelivery, which the inbox absorbs.
- **Ordering is per key within a partition.** Messages are keyed by order id. Nothing assumes
  ordering across orders, partitions or topics. State guards (transition tables, aggregate
  versions) reject out-of-order or late messages instead of applying them.
- **Contracts:** a JSON envelope with `schemaVersion`, an allowlist of message types, tolerant
  readers and additive-only evolution within v1. Unknown types and newer versions are poison
  messages and go to a dead-letter topic, never reinterpreted (`contracts/events`).
- **Local topology:** one KRaft broker with replication factor 1. This is explicitly not high
  availability.

## Consequences

- Duplicates are normal and harmless by construction. The tests inject them on purpose.
- Every consumer needs an inbox table and must commit offsets after its database commit.
- The guarantee we claim is "no duplicate business effect and no lost acknowledged work under the
  tested failure modes". We do not claim exactly-once delivery.
