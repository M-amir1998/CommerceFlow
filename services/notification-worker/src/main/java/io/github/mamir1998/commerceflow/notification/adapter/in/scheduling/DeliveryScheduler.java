package io.github.mamir1998.commerceflow.notification.adapter.in.scheduling;

import io.github.mamir1998.commerceflow.notification.application.NotificationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/** Periodically delivers due notifications. Safe on several instances (SKIP LOCKED claims). */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "commerceflow.notifications.delivery-enabled", havingValue = "true")
class DeliveryScheduler {

  private static final Logger log = LoggerFactory.getLogger(DeliveryScheduler.class);
  private final NotificationService notifications;
  private final int batch;

  DeliveryScheduler(
      NotificationService notifications,
      @Value("${commerceflow.notifications.delivery-batch:50}") int batch) {
    this.notifications = notifications;
    this.batch = batch;
  }

  @Scheduled(fixedDelayString = "${commerceflow.notifications.delivery-interval}")
  void deliver() {
    try {
      notifications.deliverDue(batch);
    } catch (RuntimeException e) {
      log.warn("Notification delivery run failed; will retry", e);
    }
  }
}
