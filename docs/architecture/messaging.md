# Messaging: topics, contracts and delivery semantics

Semantics: [ADR 0006](../adr/0006-kafka-at-least-once-with-idempotent-effects.md). Contracts:
[`contracts/events`](../../contracts/events) (records, codec, JSON Schemas) and
[`contracts/examples`](../../contracts/examples) (one example envelope per message type).

> Status (milestone 6): contracts, the local broker, the transactional outbox relay and idempotent
> consumers with an inbox and DLQ are implemented. The order service publishes `OrderPlaced`, and
> inventory consumes `inventory.commands` and replies on `inventory.events`. The saga that sends
> those commands comes in milestone 8.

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

## Transactional outbox and relay

Library: [`libs/messaging`](../../libs/messaging) ([ADR 0007](../adr/0007-shared-messaging-mechanism-library.md)).

```mermaid
sequenceDiagram
  participant S as Service transaction
  participant DB as service DB
  participant R as OutboxRelay
  participant K as Kafka
  S->>DB: BEGIN; business change; INSERT outbox_message (PENDING); COMMIT
  R->>DB: claim: lease due rows FOR UPDATE SKIP LOCKED (one per aggregate, oldest seq)
  R->>K: send envelopes (acks=all, idempotent producer); wait for ack
  alt acked
    R->>DB: mark PUBLISHED
  else retryable error (broker down, timeout)
    R->>DB: attempts+1, next_attempt_at = now + backoff (capped, jitter), stays PENDING
  else non-retryable (too large, serialization, invalid topic, authz)
    R->>DB: FAILED (alert); blocks only this aggregate
  end
```

| Property | How | Test (`OutboxRelayIT`, real PostgreSQL and Kafka) |
|---|---|---|
| No event without its state change, and no state change without its event | outbox row in the same transaction | `OrderPublishingIT`, `OrderIdempotencyIT` |
| Per-aggregate order | `seq` identity; claim only if no older unpublished row for the aggregate | `publishesEnvelopesWithHeadersInPerAggregateOrderAndMarksThemPublished` |
| Concurrent relays: no double ownership, order kept | `FOR UPDATE SKIP LOCKED` plus lease | `twoConcurrentRelaysKeepPerAggregateOrderWithoutDuplicates` |
| Crash after ack, before mark: republished with the **same event id** | lease expiry; consumers dedupe | `crashAfterPublishBeforeMarkRepublishesWithTheSameEventId` |
| Broker outage of any length: nothing abandoned, backlog drains | retryable errors stay PENDING, backoff capped at 30 s | `brokerOutageKeepsMessagesPendingAndTheBacklogDrainsAfterRecovery` (container paused for 4 retry rounds) |
| Poison message stops only its aggregate | non-retryable becomes FAILED | `permanentFailureBlocksOnlyItsAggregate` |
| No database lock held during network I/O | claim, publish and mark are separate short steps | by construction (see `OutboxRelay`) |

Metrics: `outbox.pending`, `outbox.failed` (alert when > 0), `outbox.oldest.pending.age.seconds`,
`outbox.published` and `outbox.publish.failures`. Published rows are deleted after 7 days in
bounded batches; unpublished rows are never deleted. Producer settings: `acks=all`,
`enable.idempotence=true`, `max.block.ms=5000`, `delivery.timeout.ms=15000`. The lease (60 s)
exceeds the send timeout (20 s), which exceeds the delivery timeout.

## Idempotent consumers (inbox) and dead letters

```mermaid
sequenceDiagram
  participant K as Kafka (inventory.commands)
  participant L as InventoryCommandListener
  participant H as InventoryCommandHandler
  participant DB as inventory DB
  K->>L: record (envelope bytes)
  L->>L: decode (poison -> DLQ, no retry)
  L->>H: handle(envelope)
  H->>DB: BEGIN
  H->>DB: INSERT inbox_message (consumer, event_id) ON CONFLICT DO NOTHING
  alt duplicate
    H->>DB: COMMIT (nothing else)
  else first delivery
    H->>DB: business command (idempotent by order id)
    H->>DB: INSERT outbox_message (reply fact, causation = event id)
    H->>DB: COMMIT
  end
  L->>K: acknowledge offset (only after the commit)
```

| Failure | Handling | Test |
|---|---|---|
| Same record delivered twice | inbox primary key: second delivery is a no-op | `InventoryMessagingIT.duplicateRecordsHaveOneEffect` |
| Crash after the DB commit, before the offset commit | redelivery; inbox absorbs it; effect and reply exist once | `redeliveryAfterCommitBeforeAckIsAbsorbedByTheInbox` (test-only fault hook) |
| Saga re-sends a command with a new event id | business idempotency by order id: stored answer, no second hold | `InventoryCommandHandlerIT.resentCommandWithANewEventIdGetsTheSameAnswerWithoutASecondHold` |
| Command arrives late (deadline passed) or has invalid data | answered with `InventoryReservationRejected` (`DEADLINE_PASSED`, `INVALID_REQUEST`); never dead-lettered, so the saga always hears back | `lateAndInvalidCommandsAreAnsweredWithRejectionsNotDeadLettered` |
| Poison (malformed, unknown type, newer version, a fact on a command topic) | no retry; `<topic>.dlq` with original topic, partition, offset and exception class headers (no stack trace); publish waits for the broker ack; the consumer continues | `poisonMessagesGoToTheDeadLetterTopicWithSafeDiagnostics`, `factsOnTheCommandTopicArePoison` |
| Database unavailable | retried every 5 s **indefinitely** (partition waits); healthy commands are never dead-lettered because PostgreSQL was down | `FailureClassificationTest` (classification only; a live database-outage drill is planned for milestone 13) |
| Other unexpected errors | 3 quick retries (200 ms to 2 s), then DLQ | `FailureClassificationTest` |

Offsets: `enable-auto-commit=false`, `ack-mode=manual_immediate`, one listener thread per
service, `isolation-level=read_committed`. Inbox rows are kept 7 days. After that, commands stay
idempotent through their business key, but a raw redelivery older than 7 days would no longer
be recognized by the inbox.

**DLQ redrive** is an operator action, not automatic replay. Inspect the record and its
`kafka_dlt-*` headers, fix the cause (for example, deploy a consumer that understands a new
version), then re-publish the original bytes to the source topic. The inbox makes an accidental
double redrive harmless. An audited redrive tool is planned with the operations work in
milestone 13.

## Local broker

```bash
docker compose up -d --wait kafka
docker compose run --rm kafka-init      # creates topics + DLQs (idempotent)
```

Containers use `kafka:29092`; the host uses `127.0.0.1:9092`, bound to loopback only.
`apache/kafka:4.2.2` (digest-pinned) matches the `kafka-clients` 4.2.2 that Spring Boot 4.1.3
manages. JVM heap is 512 MB and the container limit 1 GB. The broker measured about 317 MiB
right after startup with the topics created.
