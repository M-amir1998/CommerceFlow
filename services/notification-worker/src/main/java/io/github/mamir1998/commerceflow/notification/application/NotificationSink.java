package io.github.mamir1998.commerceflow.notification.application;

import java.util.UUID;

/**
 * Where notifications go. The only implementation is a local fake (log line); there is no email,
 * SMS or third-party integration, and recipients are synthetic {@code example.invalid} addresses.
 */
public interface NotificationSink {

  /**
   * @param notificationId stable id a real sink could use to deduplicate repeated deliveries
   * @throws RuntimeException if the delivery failed (it will be retried)
   */
  void send(UUID notificationId, String recipient, String body);
}
