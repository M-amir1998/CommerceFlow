package io.github.mamir1998.commerceflow.order.application.saga;

import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages;
import io.github.mamir1998.commerceflow.contracts.events.MessageType;
import io.github.mamir1998.commerceflow.contracts.events.OrderMessages;
import io.github.mamir1998.commerceflow.contracts.events.PaymentMessages;
import io.github.mamir1998.commerceflow.messaging.OutboxMessage;
import io.github.mamir1998.commerceflow.order.application.IdGenerator;
import io.github.mamir1998.commerceflow.order.application.saga.CheckoutSaga.SagaState;
import io.github.mamir1998.commerceflow.order.application.saga.CheckoutSaga.Step;
import io.github.mamir1998.commerceflow.order.domain.Order;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Turns saga steps into outbox messages. Commands are rebuilt from the stored saga state, so a
 * re-sent command carries exactly the same operation ids as the first one; receivers treat it as
 * the same request.
 */
@Component
public class SagaMessages {

  private final IdGenerator ids;

  public SagaMessages(IdGenerator ids) {
    this.ids = ids;
  }

  public List<OutboxMessage> build(
      List<Step> steps,
      Order order,
      SagaState saga,
      Instant reservationExpiresAt,
      long aggregateVersion,
      Optional<UUID> causationId,
      Instant now) {
    return steps.stream()
        .map(
            step ->
                message(
                    payload(step, order, saga, reservationExpiresAt),
                    order,
                    aggregateVersion,
                    causationId,
                    now))
        .toList();
  }

  private static Record payload(
      Step step, Order order, SagaState saga, Instant reservationExpiresAt) {
    UUID orderId = order.id();
    long total = order.total().minorUnits();
    String currency = order.total().currency().getCurrencyCode();
    return switch (step) {
      case RESERVE_INVENTORY ->
          new InventoryMessages.ReserveInventory(
              orderId,
              order.lines().stream()
                  .map(l -> new InventoryMessages.Line(l.sku().value(), l.quantity()))
                  .toList(),
              reservationExpiresAt);
      case AUTHORIZE_PAYMENT ->
          new PaymentMessages.AuthorizePayment(
              orderId, saga.authorizationId().orElseThrow(), total, currency);
      case COMMIT_INVENTORY -> new InventoryMessages.CommitInventory(orderId);
      case CAPTURE_PAYMENT ->
          new PaymentMessages.CapturePayment(
              orderId,
              saga.captureId().orElseThrow(),
              saga.authorizationId().orElseThrow(),
              total,
              currency);
      case RELEASE_INVENTORY -> new InventoryMessages.ReleaseInventory(orderId);
      case REVERSE_INVENTORY -> new InventoryMessages.ReverseInventory(orderId);
      case VOID_PAYMENT ->
          new PaymentMessages.VoidPayment(
              orderId, saga.voidId().orElseThrow(), saga.authorizationId().orElseThrow());
      case PUBLISH_ORDER_CONFIRMED ->
          new OrderMessages.OrderConfirmed(orderId, order.customerId(), total, currency);
      case PUBLISH_ORDER_FAILED ->
          new OrderMessages.OrderFailed(orderId, saga.failureReason().orElse("FAILED"));
      case PUBLISH_ORDER_NEEDS_REVIEW ->
          new OrderMessages.OrderNeedsReview(orderId, saga.reviewNote().orElse("NEEDS_REVIEW"));
    };
  }

  private OutboxMessage message(
      Record payload, Order order, long aggregateVersion, Optional<UUID> causationId, Instant now) {
    MessageType type = MessageType.of(payload);
    return new OutboxMessage(
        ids.newId(),
        "Order",
        order.id(),
        aggregateVersion,
        type.typeName(),
        MessageType.CURRENT_SCHEMA_VERSION,
        type.topic(),
        order.id().toString(),
        payload,
        order.id(),
        causationId,
        now);
  }
}
