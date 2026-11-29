package io.github.mamir1998.commerceflow.order.adapter.in.messaging;

import io.github.mamir1998.commerceflow.contracts.events.EnvelopeCodec;
import io.github.mamir1998.commerceflow.contracts.events.Topics;
import io.github.mamir1998.commerceflow.order.application.saga.SagaCoordinator;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

/**
 * Kafka adapter feeding inventory and payment facts into the checkout saga. Acknowledges only after
 * the saga transaction committed; poison goes to the topic's DLQ via the shared error handler.
 */
@Component
@ConditionalOnProperty(
    name = "commerceflow.saga.consumer-enabled",
    havingValue = "true",
    matchIfMissing = true)
class SagaFactListener {

  private final SagaCoordinator saga;
  private final EnvelopeCodec codec;

  SagaFactListener(SagaCoordinator saga, EnvelopeCodec codec) {
    this.saga = saga;
    this.codec = codec;
  }

  @KafkaListener(
      topics = {Topics.INVENTORY_EVENTS, Topics.PAYMENT_EVENTS},
      groupId = "${commerceflow.saga.consumer-group:order-saga}")
  void onFact(ConsumerRecord<String, byte[]> record, Acknowledgment ack) {
    saga.onFact(codec.decode(record.value()));
    ack.acknowledge();
  }
}
