package io.github.mamir1998.commerceflow.contracts.events;

import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The allowlist of message types: name, topic, kind, payload record and highest supported schema
 * version. A consumer decodes a payload only into the class registered here for the envelope's
 * {@code eventType}. Type names in the message never select a Java class (no polymorphic
 * deserialization), so a crafted message cannot instantiate arbitrary classes.
 */
public enum MessageType {
  RESERVE_INVENTORY(
      "ReserveInventory",
      Topics.INVENTORY_COMMANDS,
      Kind.COMMAND,
      InventoryMessages.ReserveInventory.class),
  COMMIT_INVENTORY(
      "CommitInventory",
      Topics.INVENTORY_COMMANDS,
      Kind.COMMAND,
      InventoryMessages.CommitInventory.class),
  RELEASE_INVENTORY(
      "ReleaseInventory",
      Topics.INVENTORY_COMMANDS,
      Kind.COMMAND,
      InventoryMessages.ReleaseInventory.class),
  REVERSE_INVENTORY(
      "ReverseInventory",
      Topics.INVENTORY_COMMANDS,
      Kind.COMMAND,
      InventoryMessages.ReverseInventory.class),
  INVENTORY_RESERVED(
      "InventoryReserved",
      Topics.INVENTORY_EVENTS,
      Kind.EVENT,
      InventoryMessages.InventoryReserved.class),
  INVENTORY_RESERVATION_REJECTED(
      "InventoryReservationRejected",
      Topics.INVENTORY_EVENTS,
      Kind.EVENT,
      InventoryMessages.InventoryReservationRejected.class),
  INVENTORY_COMMITTED(
      "InventoryCommitted",
      Topics.INVENTORY_EVENTS,
      Kind.EVENT,
      InventoryMessages.InventoryCommitted.class),
  INVENTORY_RELEASED(
      "InventoryReleased",
      Topics.INVENTORY_EVENTS,
      Kind.EVENT,
      InventoryMessages.InventoryReleased.class),
  INVENTORY_REVERSED(
      "InventoryReversed",
      Topics.INVENTORY_EVENTS,
      Kind.EVENT,
      InventoryMessages.InventoryReversed.class),
  INVENTORY_COMMAND_REJECTED(
      "InventoryCommandRejected",
      Topics.INVENTORY_EVENTS,
      Kind.EVENT,
      InventoryMessages.InventoryCommandRejected.class),
  AUTHORIZE_PAYMENT(
      "AuthorizePayment",
      Topics.PAYMENT_COMMANDS,
      Kind.COMMAND,
      PaymentMessages.AuthorizePayment.class),
  CAPTURE_PAYMENT(
      "CapturePayment",
      Topics.PAYMENT_COMMANDS,
      Kind.COMMAND,
      PaymentMessages.CapturePayment.class),
  VOID_PAYMENT(
      "VoidPayment", Topics.PAYMENT_COMMANDS, Kind.COMMAND, PaymentMessages.VoidPayment.class),
  REFUND_PAYMENT(
      "RefundPayment", Topics.PAYMENT_COMMANDS, Kind.COMMAND, PaymentMessages.RefundPayment.class),
  PAYMENT_AUTHORIZED(
      "PaymentAuthorized",
      Topics.PAYMENT_EVENTS,
      Kind.EVENT,
      PaymentMessages.PaymentAuthorized.class),
  PAYMENT_DECLINED(
      "PaymentDeclined", Topics.PAYMENT_EVENTS, Kind.EVENT, PaymentMessages.PaymentDeclined.class),
  PAYMENT_CAPTURED(
      "PaymentCaptured", Topics.PAYMENT_EVENTS, Kind.EVENT, PaymentMessages.PaymentCaptured.class),
  PAYMENT_VOIDED(
      "PaymentVoided", Topics.PAYMENT_EVENTS, Kind.EVENT, PaymentMessages.PaymentVoided.class),
  PAYMENT_REFUNDED(
      "PaymentRefunded", Topics.PAYMENT_EVENTS, Kind.EVENT, PaymentMessages.PaymentRefunded.class),
  PAYMENT_OPERATION_FAILED(
      "PaymentOperationFailed",
      Topics.PAYMENT_EVENTS,
      Kind.EVENT,
      PaymentMessages.PaymentOperationFailed.class),
  PAYMENT_OUTCOME_UNKNOWN(
      "PaymentOutcomeUnknown",
      Topics.PAYMENT_EVENTS,
      Kind.EVENT,
      PaymentMessages.PaymentOutcomeUnknown.class),
  ORDER_PLACED("OrderPlaced", Topics.ORDER_EVENTS, Kind.EVENT, OrderMessages.OrderPlaced.class),
  ORDER_CONFIRMED(
      "OrderConfirmed", Topics.ORDER_EVENTS, Kind.EVENT, OrderMessages.OrderConfirmed.class),
  ORDER_FAILED("OrderFailed", Topics.ORDER_EVENTS, Kind.EVENT, OrderMessages.OrderFailed.class),
  ORDER_NEEDS_REVIEW(
      "OrderNeedsReview", Topics.ORDER_EVENTS, Kind.EVENT, OrderMessages.OrderNeedsReview.class);

  /** Commands ask the owning service to do something; events state that something happened. */
  public enum Kind {
    COMMAND,
    EVENT
  }

  /** Highest payload schema version this code understands. v1 evolves only additively. */
  public static final int CURRENT_SCHEMA_VERSION = 1;

  private static final Map<String, MessageType> BY_NAME =
      Arrays.stream(values())
          .collect(Collectors.toUnmodifiableMap(MessageType::typeName, Function.identity()));

  private final String typeName;
  private final String topic;
  private final Kind kind;
  private final Class<? extends Record> payloadClass;

  MessageType(String typeName, String topic, Kind kind, Class<? extends Record> payloadClass) {
    this.typeName = typeName;
    this.topic = topic;
    this.kind = kind;
    this.payloadClass = payloadClass;
  }

  public static Optional<MessageType> byName(String typeName) {
    return Optional.ofNullable(BY_NAME.get(typeName));
  }

  public static MessageType of(Record payload) {
    return Arrays.stream(values())
        .filter(t -> t.payloadClass.equals(payload.getClass()))
        .findFirst()
        .orElseThrow(
            () -> new IllegalArgumentException("Not a registered payload: " + payload.getClass()));
  }

  public String typeName() {
    return typeName;
  }

  public String topic() {
    return topic;
  }

  public Kind kind() {
    return kind;
  }

  public Class<? extends Record> payloadClass() {
    return payloadClass;
  }

  /** Classpath location of the payload's JSON Schema. */
  public String schemaResource() {
    return "/schemas/v1/" + typeName + ".schema.json";
  }
}
