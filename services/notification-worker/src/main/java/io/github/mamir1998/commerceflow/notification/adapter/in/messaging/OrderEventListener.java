package io.github.mamir1998.commerceflow.notification.adapter.in.messaging;

import io.github.mamir1998.commerceflow.contracts.events.EnvelopeCodec;
import io.github.mamir1998.commerceflow.contracts.events.Topics;
import io.github.mamir1998.commerceflow.notification.application.NotificationService;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

/**
 * Kafka adapter for {@code order.events}: decode, record, acknowledge after the transaction
 * committed. Poison messages go to {@code order.events.dlq} through the shared error handler.
 */
@Component
@ConditionalOnProperty(
    name = "commerceflow.notifications.consumer-enabled",
    havingValue = "true",
    matchIfMissing = true)
class OrderEventListener {

  private final NotificationService notifications;
  private final EnvelopeCodec codec;

  OrderEventListener(NotificationService notifications, EnvelopeCodec codec) {
    this.notifications = notifications;
    this.codec = codec;
  }

  @KafkaListener(
      topics = Topics.ORDER_EVENTS,
      groupId = "${commerceflow.notifications.consumer-group:notification-worker}")
  void onEvent(ConsumerRecord<String, byte[]> record, Acknowledgment ack) {
    notifications.onOrderEvent(codec.decode(record.value()));
    ack.acknowledge();
  }
}
