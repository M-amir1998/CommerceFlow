package io.github.mamir1998.commerceflow.contracts.events;

/**
 * Kafka topics. Commands go to the topic of the service that executes them; facts go to the topic
 * of the service that owns them. Every message is keyed by the order id, so Kafka keeps the
 * messages of one order in order <em>within a partition</em>. There is no ordering across
 * partitions or across topics, and consumers must not assume any.
 */
public final class Topics {

  private Topics() {}

  /** Commands executed by inventory-service (reserve, commit, release, reverse). */
  public static final String INVENTORY_COMMANDS = "inventory.commands";

  /** Facts published by inventory-service (reserved, rejected, committed, ...). */
  public static final String INVENTORY_EVENTS = "inventory.events";

  /** Commands executed by payment-service (authorize, capture, void, refund). */
  public static final String PAYMENT_COMMANDS = "payment.commands";

  /** Facts published by payment-service. */
  public static final String PAYMENT_EVENTS = "payment.events";

  /** Facts published by order-service (placed, confirmed, failed, needs review). */
  public static final String ORDER_EVENTS = "order.events";

  /** Suffix of the per-topic dead-letter topic, e.g. {@code inventory.commands.dlq}. */
  public static final String DLQ_SUFFIX = ".dlq";
}
