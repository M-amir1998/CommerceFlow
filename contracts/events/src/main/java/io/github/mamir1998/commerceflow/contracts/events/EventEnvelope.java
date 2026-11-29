package io.github.mamir1998.commerceflow.contracts.events;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/**
 * Versioned envelope around every command and event on Kafka. Schema: {@code
 * schemas/v1/envelope.schema.json}.
 *
 * @param eventId unique per message; consumers deduplicate on it (inbox, milestone 6)
 * @param eventType e.g. {@code ReserveInventory} (command) or {@code InventoryReserved} (fact)
 * @param schemaVersion payload schema version; v1 evolves only additively
 * @param occurredAt when the producing state change was committed (UTC)
 * @param producer the producing service, e.g. {@code order-service}
 * @param aggregateType the aggregate the message is about, e.g. {@code Order}
 * @param aggregateId its id; also the Kafka message key, so one order's messages stay ordered
 * @param aggregateVersion version of the aggregate after the change, to detect stale messages
 * @param correlationId ties together every message of one checkout (the order id)
 * @param causationId the message that caused this one, or null for the first in a chain
 * @param payload type-specific body; decoded only into the allowlisted record for {@code eventType}
 */
public record EventEnvelope(
    UUID eventId,
    String eventType,
    int schemaVersion,
    Instant occurredAt,
    String producer,
    String aggregateType,
    UUID aggregateId,
    long aggregateVersion,
    UUID correlationId,
    UUID causationId,
    JsonNode payload) {

  public EventEnvelope {
    Objects.requireNonNull(eventId, "eventId");
    Objects.requireNonNull(eventType, "eventType");
    Objects.requireNonNull(occurredAt, "occurredAt");
    Objects.requireNonNull(producer, "producer");
    Objects.requireNonNull(aggregateType, "aggregateType");
    Objects.requireNonNull(aggregateId, "aggregateId");
    Objects.requireNonNull(correlationId, "correlationId");
    Objects.requireNonNull(payload, "payload");
    if (schemaVersion < 1) {
      throw new IllegalArgumentException("schemaVersion must be >= 1");
    }
    if (aggregateVersion < 0) {
      throw new IllegalArgumentException("aggregateVersion must be >= 0");
    }
  }
}
