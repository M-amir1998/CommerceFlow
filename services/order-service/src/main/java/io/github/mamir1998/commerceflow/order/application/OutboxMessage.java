package io.github.mamir1998.commerceflow.order.application;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * A message to publish, written to the outbox table in the same transaction as the state change
 * that causes it. Either both commit or neither does, so no state change can be "lost" from the
 * event stream and no event can describe a change that was rolled back.
 *
 * @param id the event id; consumers deduplicate on it
 * @param payload a registered contract record ({@code contracts/events}); serialized to JSON by the
 *     persistence adapter with the shared codec
 * @param key Kafka message key; the order id, so all messages of one order keep their order
 */
public record OutboxMessage(
    UUID id,
    String aggregateType,
    UUID aggregateId,
    long aggregateVersion,
    String type,
    int schemaVersion,
    String topic,
    String key,
    Record payload,
    UUID correlationId,
    Optional<UUID> causationId,
    Instant createdAt) {

  public OutboxMessage {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(type, "type");
    Objects.requireNonNull(topic, "topic");
    Objects.requireNonNull(key, "key");
    Objects.requireNonNull(payload, "payload");
    Objects.requireNonNull(correlationId, "correlationId");
    Objects.requireNonNull(causationId, "causationId");
    Objects.requireNonNull(createdAt, "createdAt");
  }
}
