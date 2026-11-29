package io.github.mamir1998.commerceflow.messaging;

import java.util.UUID;

/**
 * Test seam for the consumer crash window that matters: after the local transaction committed,
 * before the Kafka offset was committed. Kafka then redelivers a message whose effect is already
 * stored; the inbox must turn that redelivery into a no-op.
 *
 * <p>Production code never defines a bean of this type and no property enables one; listeners use
 * {@link #NONE} unless a test context registers an implementation.
 */
@FunctionalInterface
public interface ConsumerFaultHook {

  ConsumerFaultHook NONE = id -> {};

  void afterCommitBeforeAck(UUID eventId);
}
