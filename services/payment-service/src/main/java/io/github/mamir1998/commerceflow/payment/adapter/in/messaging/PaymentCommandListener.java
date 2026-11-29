package io.github.mamir1998.commerceflow.payment.adapter.in.messaging;

import io.github.mamir1998.commerceflow.contracts.events.EnvelopeCodec;
import io.github.mamir1998.commerceflow.contracts.events.Topics;
import io.github.mamir1998.commerceflow.payment.application.PaymentProcessor;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

/**
 * Kafka adapter for {@code payment.commands}: decode, delegate, acknowledge after the processor
 * returned. Poison messages go to {@code payment.commands.dlq} through the shared error handler.
 */
@Component
@ConditionalOnProperty(
    name = "commerceflow.payments.consumer-enabled",
    havingValue = "true",
    matchIfMissing = true)
class PaymentCommandListener {

  private final PaymentProcessor processor;
  private final EnvelopeCodec codec;

  PaymentCommandListener(PaymentProcessor processor, EnvelopeCodec codec) {
    this.processor = processor;
    this.codec = codec;
  }

  @KafkaListener(
      topics = Topics.PAYMENT_COMMANDS,
      groupId = "${commerceflow.payments.consumer-group:payment-service}")
  void onCommand(ConsumerRecord<String, byte[]> record, Acknowledgment ack) {
    processor.handle(codec.decode(record.value()));
    ack.acknowledge();
  }
}
