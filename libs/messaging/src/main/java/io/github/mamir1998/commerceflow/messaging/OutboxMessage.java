package io.github.mamir1998.commerceflow.messaging;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * A message to publish, written to the service's {@code outbox_message} table in the <em>same
 * transaction</em> as the state change that causes it. Either both commit or neither does, so no
 * state change can be missing from the event stream and no event can describe a rolled-back change.
 * The relay publishes it later, at least once.
 *
 * @param id the event id; consumers deduplicate on it, and it survives republishing
 * @param payload a registered contract record ({@code contracts/events})
 * @param key Kafka message key (the order id), so one aggregate's messages stay in one partition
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
    Objects.requireNonNull(aggregateType, "aggregateType");
    Objects.requireNonNull(aggregateId, "aggregateId");
    Objects.requireNonNull(type, "type");
    Objects.requireNonNull(topic, "topic");
    Objects.requireNonNull(key, "key");
    Objects.requireNonNull(payload, "payload");
    Objects.requireNonNull(correlationId, "correlationId");
    Objects.requireNonNull(causationId, "causationId");
    Objects.requireNonNull(createdAt, "createdAt");
  }
}
