# Messaging: topics, contracts and delivery semantics

Semantics: [ADR 0006](../adr/0006-kafka-at-least-once-with-idempotent-effects.md). Contracts:
[`contracts/events`](../../contracts/events) (records, codec, JSON Schemas) and
[`contracts/examples`](../../contracts/examples) (one example envelope per message type).

> Status (milestone 5): contracts, schemas, codec, a local KRaft broker with topics, and a
> real-broker smoke test are implemented. Services do not publish or consume yet: the outbox
> relay and the consumers come in milestone 6.

## Topics

| Topic | Kind | Producer | Consumer | Messages |
|---|---|---|---|---|
| `inventory.commands` | commands | order saga | inventory | ReserveInventory, CommitInventory, ReleaseInventory, ReverseInventory |
| `inventory.events` | facts | inventory | order saga | InventoryReserved, InventoryReservationRejected, InventoryCommitted, InventoryReleased, InventoryReversed, InventoryCommandRejected |
| `payment.commands` | commands | order saga | payment | AuthorizePayment, CapturePayment, VoidPayment, RefundPayment |
| `payment.events` | facts | payment | order saga | PaymentAuthorized, PaymentDeclined, PaymentCaptured, PaymentVoided, PaymentRefunded, PaymentOperationFailed, PaymentOutcomeUnknown |
| `order.events` | facts | order | notification worker, others | OrderPlaced, OrderConfirmed, OrderFailed, OrderNeedsReview |
| `<topic>.dlq` | dead letters | any consumer | operators | poison messages with safe diagnostics |

- **Key:** the order id, for every message, so one order's messages stay in order within a
  partition. Business topics have 3 partitions; DLQs have 1.
- **Retention (local):** 24 h on business topics and 7 days on DLQs. `max.message.bytes` is
  1 MiB at the broker, and the codec enforces 64 KiB per message.
- **Auto-create is off.** Topics come from
  [`deployment/compose/kafka/create-topics.sh`](../../deployment/compose/kafka/create-topics.sh).

## Envelope (v1)

```json
{
  "eventId": "uuid, unique per message (consumers deduplicate on it)",
  "eventType": "ReserveInventory",
  "schemaVersion": 1,
  "occurredAt": "2026-06-01T10:00:00Z",
  "producer": "order-service",
  "aggregateType": "Order", "aggregateId": "uuid", "aggregateVersion": 1,
  "correlationId": "uuid (the order id: ties a checkout together)",
  "causationId": "uuid of the message that caused this one, or null",
  "payload": { "...": "type-specific, see schemas/v1/<eventType>.schema.json" }
}
```

Kafka headers `cf-event-id`, `cf-event-type`, `cf-schema-version`, `cf-correlation-id` and
`cf-causation-id` repeat envelope fields for routing and inspection. The body stays
authoritative. Consumers ignore every other header, and no header ever carries a token, a
secret or customer data.

## Commands vs facts

Commands (imperative names) ask the owning service to act, and that service decides. Facts
(past-tense names) report what already happened, and nobody can refuse them. Payment results
distinguish three cases:

1. success: `PaymentAuthorized` / `PaymentCaptured` / ...;
2. a definite business outcome: `PaymentDeclined`, or `PaymentOperationFailed` with nothing
   charged;
3. **unknown**: `PaymentOutcomeUnknown`. This is never treated as failure. The saga sends the
   order to manual review until reconciliation, using the same `operationId`, settles it.

## Schema evolution rules

- **Within v1, changes are additive only:** a new optional field, or a new message type with its
  schema and example. Never rename, remove, retype or newly require a field.
- **Consumers are tolerant readers:** unknown fields are ignored (`additionalProperties: true`,
  codec `FAIL_ON_UNKNOWN_PROPERTIES=false`). Missing required fields fail the record constructor,
  and the message is treated as poison.
- **Breaking changes** need a new major `schemaVersion`. Consumers reject versions above the one
  they support (`UNSUPPORTED_VERSION`) instead of guessing. A rollout publishes both versions, or
  upgrades consumers first.
- **No polymorphic deserialization:** the payload class comes from the `MessageType` allowlist,
  never from the message. Java native serialization is not used anywhere.

Tests (`contracts/events`):

| Check | Test |
|---|---|
| Every example validates against the envelope and payload schemas (JSON Schema 2020-12) | `ContractSchemaTest.exampleValidatesAndRoundTripsThroughTheRecord` (25 types) |
| Example to record to JSON round-trips and stays schema-valid (consumer and producer side) | same |
| Record fields and schema properties are identical; every v1 field is required; additional properties are allowed | `recordAndSchemaDeclareTheSameFields` |
| Commands live on `*.commands`, past-tense facts on `*.events` | `commandsAndEventsAreNamedAccordingly` |
| Unknown type, newer version, missing field, invalid value, malformed, oversized: each is poison with a reason; nothing echoed | `EnvelopeCodecTest` |
| `@class` in a payload cannot pick a class; extra fields are tolerated | `EnvelopeCodecTest` |
| Real broker (apache/kafka 4.2.2, KRaft): produce and consume envelopes, headers kept, per-key order and partition | `KafkaBrokerSmokeIT` |

## Local broker

```bash
docker compose up -d --wait kafka
docker compose run --rm kafka-init      # creates topics + DLQs (idempotent)
```

Containers use `kafka:29092`; the host uses `127.0.0.1:9092`, bound to loopback only.
`apache/kafka:4.2.2` (digest-pinned) matches the `kafka-clients` 4.2.2 that Spring Boot 4.1.3
manages. JVM heap is 512 MB and the container limit 1 GB. The broker measured about 317 MiB
right after startup with the topics created.
