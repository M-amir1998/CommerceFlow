package io.github.mamir1998.commerceflow.messaging;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Relay-side SQL for the outbox table. Each method is one short statement; the relay runs each in
 * its own transaction so no database lock is ever held while waiting for Kafka.
 */
public class OutboxStore {

  /** A row claimed for publishing. */
  public record ClaimedMessage(
      UUID id,
      long seq,
      String aggregateType,
      UUID aggregateId,
      long aggregateVersion,
      String type,
      int schemaVersion,
      String topic,
      String key,
      String payloadJson,
      UUID correlationId,
      UUID causationId,
      int attempts,
      Instant createdAt,
      String traceParent) {}

  /** Backlog gauge values. */
  public record Backlog(long pending, long failed, Optional<Instant> oldestPendingCreatedAt) {}

  private final JdbcClient jdbc;

  public OutboxStore(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  /**
   * Claims up to {@code limit} due messages by setting a lease, using {@code FOR UPDATE SKIP
   * LOCKED} so concurrent relays never claim the same row.
   *
   * <p><b>Per-aggregate order:</b> a message is eligible only if no older ({@code seq}) message of
   * the same aggregate is still unpublished (pending, leased or failed). So at most one message per
   * aggregate is in flight, and a failed message blocks its aggregate (alerted) instead of letting
   * later messages overtake it. This is sound because one aggregate's messages are written by
   * transactions that are already serialized by the aggregate's row lock, so {@code seq} order
   * equals commit order.
   *
   * <p><b>Cost:</b> the eligible messages are the head (lowest {@code seq}) of each aggregate's
   * unpublished messages: one ordered pass over the {@code (aggregate_id, seq)} partial index,
   * computed once, of which at most {@code limit} ids are then locked by primary key. Linear in the
   * backlog. The earlier {@code NOT EXISTS} form was correct but, with statistics that still
   * described an empty backlog, PostgreSQL ran it as a nested loop over the whole index per row:
   * 33.6 s for a 12,000-message backlog (beyond the 5 s statement timeout, so the relay stalled
   * when it was most needed), against 17 ms for this form on the same data (see
   * docs/benchmarks/checkout-load.md).
   */
  public List<ClaimedMessage> claim(Instant now, Instant leaseUntil, int limit) {
    return jdbc
        .sql(
            """
            WITH candidates AS (
                SELECT o.id FROM outbox_message o
                WHERE o.id = ANY (ARRAY(
                        SELECT h.id FROM (
                            SELECT DISTINCT ON (aggregate_id) id, seq, status, next_attempt_at,
                                   lease_until
                            FROM outbox_message
                            WHERE status <> 'PUBLISHED'
                            ORDER BY aggregate_id, seq) h
                        WHERE h.status = 'PENDING'
                          AND h.next_attempt_at <= :now
                          AND (h.lease_until IS NULL OR h.lease_until < :now)
                        ORDER BY h.seq
                        LIMIT :limit))
                  AND o.status = 'PENDING'
                  AND (o.lease_until IS NULL OR o.lease_until < :now)
                ORDER BY o.seq
                FOR UPDATE OF o SKIP LOCKED)
            UPDATE outbox_message m
            SET lease_until = :leaseUntil, attempts = m.attempts + 1
            FROM candidates c
            WHERE m.id = c.id
            RETURNING m.id, m.seq, m.aggregate_type, m.aggregate_id, m.aggregate_version,
                      m.message_type, m.schema_version, m.topic, m.message_key, m.payload::text AS payload,
                      m.correlation_id, m.causation_id, m.attempts, m.created_at, m.trace_parent
            """)
        .param("now", utc(now))
        .param("leaseUntil", utc(leaseUntil))
        .param("limit", limit)
        .query(OutboxStore::claimedRow)
        .list()
        .stream()
        .sorted((a, b) -> Long.compare(a.seq(), b.seq()))
        .toList();
  }

  public void markPublished(UUID id, Instant now) {
    jdbc.sql(
            """
            UPDATE outbox_message
            SET status = 'PUBLISHED', published_at = :now, lease_until = NULL, last_error = NULL
            WHERE id = :id AND status = 'PENDING'
            """)
        .param("now", utc(now))
        .param("id", id)
        .update();
  }

  /**
   * Records a failed attempt. Retryable failures stay PENDING with a later {@code next_attempt_at};
   * non-retryable ones become FAILED (alerted, operator action).
   */
  public void recordFailure(UUID id, Instant nextAttemptAt, String error, boolean terminal) {
    jdbc.sql(
            """
            UPDATE outbox_message
            SET status = CASE WHEN :terminal THEN 'FAILED' ELSE 'PENDING' END,
                next_attempt_at = :next, lease_until = NULL, last_error = :error
            WHERE id = :id AND status = 'PENDING'
            """)
        .param("terminal", terminal)
        .param("next", utc(nextAttemptAt))
        .param("error", error.length() > 500 ? error.substring(0, 500) : error)
        .param("id", id)
        .update();
  }

  public Backlog backlog() {
    return jdbc.sql(
            """
            SELECT count(*) FILTER (WHERE status = 'PENDING') AS pending,
                   count(*) FILTER (WHERE status = 'FAILED') AS failed,
                   min(created_at) FILTER (WHERE status = 'PENDING') AS oldest
            FROM outbox_message WHERE status <> 'PUBLISHED'
            """)
        .query(
            (rs, n) ->
                new Backlog(
                    rs.getLong("pending"),
                    rs.getLong("failed"),
                    Optional.ofNullable(rs.getObject("oldest", OffsetDateTime.class))
                        .map(OffsetDateTime::toInstant)))
        .single();
  }

  /**
   * Deletes published rows older than {@code cutoff}, at most {@code limit} per call. Unpublished
   * rows are never deleted.
   */
  public int deletePublishedBefore(Instant cutoff, int limit) {
    return jdbc.sql(
            """
            DELETE FROM outbox_message WHERE id IN (
                SELECT id FROM outbox_message
                WHERE status = 'PUBLISHED' AND published_at < :cutoff
                LIMIT :limit)
            """)
        .param("cutoff", utc(cutoff))
        .param("limit", limit)
        .update();
  }

  private static ClaimedMessage claimedRow(ResultSet rs, int rowNum) throws SQLException {
    return new ClaimedMessage(
        rs.getObject("id", UUID.class),
        rs.getLong("seq"),
        rs.getString("aggregate_type"),
        rs.getObject("aggregate_id", UUID.class),
        rs.getLong("aggregate_version"),
        rs.getString("message_type"),
        rs.getInt("schema_version"),
        rs.getString("topic"),
        rs.getString("message_key"),
        rs.getString("payload"),
        rs.getObject("correlation_id", UUID.class),
        rs.getObject("causation_id", UUID.class),
        rs.getInt("attempts"),
        rs.getObject("created_at", OffsetDateTime.class).toInstant(),
        rs.getString("trace_parent"));
  }

  private static OffsetDateTime utc(Instant instant) {
    return instant.atOffset(ZoneOffset.UTC);
  }
}
