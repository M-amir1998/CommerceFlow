package io.github.mamir1998.commerceflow.messaging;

import java.util.UUID;

/**
 * Test seam for crash simulation at the one boundary that matters for duplicates: after the broker
 * acknowledged a message, before the outbox row is marked published.
 *
 * <p>Production code never defines a bean of this type, and no property can enable one: the relay
 * uses {@link #NONE} unless a test context registers an implementation.
 */
@FunctionalInterface
public interface RelayFaultHook {

  RelayFaultHook NONE = id -> {};

  /** Called after the broker acknowledged {@code messageId}, before it is marked published. */
  void afterPublishBeforeMark(UUID messageId);
}
