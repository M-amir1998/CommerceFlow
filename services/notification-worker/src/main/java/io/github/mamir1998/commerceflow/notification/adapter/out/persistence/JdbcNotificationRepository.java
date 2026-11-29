package io.github.mamir1998.commerceflow.notification.adapter.out.persistence;

import io.github.mamir1998.commerceflow.notification.application.NotificationRepository;
import io.github.mamir1998.commerceflow.notification.application.NotificationService.NewNotification;
import io.github.mamir1998.commerceflow.notification.application.NotificationService.NotificationView;
import io.github.mamir1998.commerceflow.notification.application.NotificationService.PendingNotification;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** PostgreSQL implementation of {@link NotificationRepository}. */
@Repository
class JdbcNotificationRepository implements NotificationRepository {

  private final JdbcClient jdbc;

  JdbcNotificationRepository(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public boolean insertIfAbsent(NewNotification n, Instant now) {
    return jdbc.sql(
                """
                INSERT INTO notification (id, notification_key, order_id, kind, recipient, body,
                    status, attempts, next_attempt_at, source_event_id, created_at)
                VALUES (:id, :key, :order, :kind, :recipient, :body, 'PENDING', 0, :now, :source, :now)
                ON CONFLICT (notification_key) DO NOTHING
                """)
            .param("id", UUID.randomUUID())
            .param("key", n.key())
            .param("order", n.orderId())
            .param("kind", n.kind())
            .param("recipient", n.recipient())
            .param("body", n.body())
            .param("source", n.sourceEventId())
            .param("now", utc(now))
            .update()
        == 1;
  }

  @Override
  public List<PendingNotification> claimDue(Instant now, Instant leaseUntil, int limit) {
    return jdbc.sql(
            """
            WITH due AS (
                SELECT id FROM notification
                WHERE status = 'PENDING' AND next_attempt_at <= :now
                  AND (lease_until IS NULL OR lease_until < :now)
                ORDER BY next_attempt_at LIMIT :limit
                FOR UPDATE SKIP LOCKED)
            UPDATE notification n SET lease_until = :lease, attempts = n.attempts + 1
            FROM due WHERE n.id = due.id
            RETURNING n.id, n.kind, n.recipient, n.body, n.attempts
            """)
        .param("now", utc(now))
        .param("lease", utc(leaseUntil))
        .param("limit", limit)
        .query(
            (rs, i) ->
                new PendingNotification(
                    rs.getObject("id", UUID.class),
                    rs.getString("kind"),
                    rs.getString("recipient"),
                    rs.getString("body"),
                    rs.getInt("attempts")))
        .list();
  }

  @Override
  public void markSent(UUID id, Instant now) {
    jdbc.sql(
            "UPDATE notification SET status = 'SENT', sent_at = :now, lease_until = NULL WHERE id = :id AND status = 'PENDING'")
        .param("now", utc(now))
        .param("id", id)
        .update();
  }

  @Override
  public void recordFailure(UUID id, Instant nextAttemptAt, String error, boolean terminal) {
    jdbc.sql(
            """
            UPDATE notification
            SET status = CASE WHEN :terminal THEN 'FAILED' ELSE 'PENDING' END,
                next_attempt_at = :next, lease_until = NULL, last_error = :error
            WHERE id = :id AND status = 'PENDING'
            """)
        .param("terminal", terminal)
        .param("next", utc(nextAttemptAt))
        .param("error", error.length() > 200 ? error.substring(0, 200) : error)
        .param("id", id)
        .update();
  }

  @Override
  public List<NotificationView> findByOrder(UUID orderId) {
    return jdbc.sql(
            """
            SELECT id, order_id, kind, recipient, status, attempts, last_error, created_at, sent_at
            FROM notification WHERE order_id = :order ORDER BY created_at, kind
            """)
        .param("order", orderId)
        .query((rs, i) -> view(rs))
        .list();
  }

  private static NotificationView view(ResultSet rs) throws SQLException {
    OffsetDateTime sent = rs.getObject("sent_at", OffsetDateTime.class);
    return new NotificationView(
        rs.getObject("id", UUID.class),
        rs.getObject("order_id", UUID.class),
        rs.getString("kind"),
        rs.getString("recipient"),
        rs.getString("status"),
        rs.getInt("attempts"),
        rs.getString("last_error"),
        rs.getObject("created_at", OffsetDateTime.class).toInstant(),
        sent == null ? null : sent.toInstant());
  }

  private static OffsetDateTime utc(Instant instant) {
    return instant.atOffset(ZoneOffset.UTC);
  }
}
