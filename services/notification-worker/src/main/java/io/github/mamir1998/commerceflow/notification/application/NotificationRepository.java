package io.github.mamir1998.commerceflow.notification.application;

import io.github.mamir1998.commerceflow.notification.application.NotificationService.NewNotification;
import io.github.mamir1998.commerceflow.notification.application.NotificationService.NotificationView;
import io.github.mamir1998.commerceflow.notification.application.NotificationService.PendingNotification;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Port for notification persistence (methods run inside the caller's transaction). */
public interface NotificationRepository {

  /** Inserts unless a notification with the same business key exists; true if inserted. */
  boolean insertIfAbsent(NewNotification notification, Instant now);

  /** Claims due PENDING notifications with SKIP LOCKED, sets a lease and increments attempts. */
  List<PendingNotification> claimDue(Instant now, Instant leaseUntil, int limit);

  void markSent(UUID id, Instant now);

  void recordFailure(UUID id, Instant nextAttemptAt, String error, boolean terminal);

  List<NotificationView> findByOrder(UUID orderId);
}
