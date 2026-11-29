package io.github.mamir1998.commerceflow.messaging;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Consumer-side deduplication. Call {@link #firstDelivery} inside the same transaction as the
 * business change: if the transaction commits, the event is recorded as processed together with its
 * effect; if it rolls back, the inbox row rolls back too and a redelivery is processed again.
 *
 * <p>Expects the service's own {@code inbox_message(consumer, event_id, received_at)} table.
 * Deduplication covers the inbox retention window; a redelivery older than that would not be
 * recognized by the inbox, which is why commands are additionally idempotent by business key (order
 * id, payment operation id).
 */
public class InboxStore {

  private final JdbcClient jdbc;

  public InboxStore(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  /**
   * Records that {@code consumer} is processing {@code eventId}. A concurrent duplicate waits on
   * the primary key until the first transaction finishes, then returns false; it never aborts the
   * caller's transaction.
   *
   * @return true the first time, false for a duplicate delivery
   */
  public boolean firstDelivery(String consumer, UUID eventId, Instant now) {
    return jdbc.sql(
                """
                INSERT INTO inbox_message (consumer, event_id, received_at)
                VALUES (:consumer, :eventId, :now)
                ON CONFLICT (consumer, event_id) DO NOTHING
                """)
            .param("consumer", consumer)
            .param("eventId", eventId)
            .param("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
            .update()
        == 1;
  }

  /** Deletes inbox rows older than {@code cutoff}, at most {@code limit} per call. */
  public int deleteReceivedBefore(Instant cutoff, int limit) {
    return jdbc.sql(
            """
            DELETE FROM inbox_message WHERE ctid IN (
                SELECT ctid FROM inbox_message WHERE received_at < :cutoff LIMIT :limit)
            """)
        .param("cutoff", OffsetDateTime.ofInstant(cutoff, ZoneOffset.UTC))
        .param("limit", limit)
        .update();
  }
}
