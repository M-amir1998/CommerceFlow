package io.github.mamir1998.commerceflow.messaging;

import io.github.mamir1998.commerceflow.contracts.events.EnvelopeCodec;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Inserts outbox rows. Must be called inside the caller's business transaction; it deliberately
 * opens none of its own, so the row commits or rolls back together with the business change.
 *
 * <p>Expects the service's own {@code outbox_message} table (see each service's Flyway migrations);
 * this library ships no schema.
 */
public class OutboxWriter {

  private final JdbcClient jdbc;
  private final EnvelopeCodec codec;
  private final TracePropagation tracing;

  public OutboxWriter(JdbcClient jdbc, EnvelopeCodec codec, TracePropagation tracing) {
    this.jdbc = jdbc;
    this.codec = codec;
    this.tracing = tracing;
  }

  public void write(OutboxMessage m) {
    jdbc.sql(
            """
            INSERT INTO outbox_message (id, aggregate_type, aggregate_id, aggregate_version,
                message_type, schema_version, topic, message_key, payload, correlation_id,
                causation_id, trace_parent, status, attempts, next_attempt_at, created_at)
            VALUES (:id, :aggregateType, :aggregateId, :aggregateVersion, :type, :schemaVersion,
                :topic, :key, CAST(:payload AS jsonb), :correlationId, :causationId, :traceParent, 'PENDING', 0,
                :createdAt, :createdAt)
            """)
        .param("id", m.id())
        .param("aggregateType", m.aggregateType())
        .param("aggregateId", m.aggregateId())
        .param("aggregateVersion", m.aggregateVersion())
        .param("type", m.type())
        .param("schemaVersion", m.schemaVersion())
        .param("topic", m.topic())
        .param("key", m.key())
        .param("payload", codec.payloadJson(m.payload()))
        .param("correlationId", m.correlationId())
        .param("causationId", m.causationId().orElse(null))
        // The current trace (an HTTP request or a consumed message), so publishing continues it.
        .param("traceParent", tracing.currentTraceparent().orElse(null))
        .param("createdAt", OffsetDateTime.ofInstant(m.createdAt(), ZoneOffset.UTC))
        .update();
  }
}
