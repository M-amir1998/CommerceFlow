package io.github.mamir1998.commerceflow.inventory.adapter.in.messaging;

import io.github.mamir1998.commerceflow.contracts.events.EnvelopeCodec;
import io.github.mamir1998.commerceflow.contracts.events.EventEnvelope;
import io.github.mamir1998.commerceflow.contracts.events.Topics;
import io.github.mamir1998.commerceflow.inventory.application.InventoryCommandHandler;
import io.github.mamir1998.commerceflow.messaging.ConsumerFaultHook;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

/**
 * Kafka adapter for {@code inventory.commands}. Thin by design: decode, delegate, acknowledge.
 *
 * <p>The offset is acknowledged only after {@link InventoryCommandHandler#handle} returned, which
 * means after its database transaction committed. A failure before that point leaves the offset
 * where it was, and the record is redelivered (the container processes a partition's records in
 * order, so a later offset is never committed past an unprocessed earlier one). Poison messages
 * throw {@code PoisonMessageException} and go to {@code inventory.commands.dlq} via the shared
 * error handler.
 */
@Component
@ConditionalOnProperty(
    name = "commerceflow.inventory.consumer-enabled",
    havingValue = "true",
    matchIfMissing = true)
class InventoryCommandListener {

  private final InventoryCommandHandler handler;
  private final EnvelopeCodec codec;
  private final ConsumerFaultHook faultHook;

  InventoryCommandListener(
      InventoryCommandHandler handler,
      EnvelopeCodec codec,
      ObjectProvider<ConsumerFaultHook> faultHook) {
    this.handler = handler;
    this.codec = codec;
    this.faultHook = faultHook.getIfAvailable(() -> ConsumerFaultHook.NONE);
  }

  @KafkaListener(
      topics = Topics.INVENTORY_COMMANDS,
      groupId = "${commerceflow.inventory.consumer-group:inventory-service}")
  void onCommand(ConsumerRecord<String, byte[]> record, Acknowledgment ack) {
    EventEnvelope envelope = codec.decode(record.value());
    handler.handle(envelope);
    faultHook.afterCommitBeforeAck(envelope.eventId());
    ack.acknowledge();
  }
}
