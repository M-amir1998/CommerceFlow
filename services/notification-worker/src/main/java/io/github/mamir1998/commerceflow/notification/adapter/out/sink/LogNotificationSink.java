package io.github.mamir1998.commerceflow.notification.adapter.out.sink;

import io.github.mamir1998.commerceflow.notification.application.NotificationSink;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** Fake sink: writes one log line per notification. Synthetic recipients only. */
@Component
class LogNotificationSink implements NotificationSink {

  private static final Logger log = LoggerFactory.getLogger("notifications.fake-sink");

  @Override
  public void send(UUID notificationId, String recipient, String body) {
    log.info("FAKE-SINK notification={} to={} body=\"{}\"", notificationId, recipient, body);
  }
}
