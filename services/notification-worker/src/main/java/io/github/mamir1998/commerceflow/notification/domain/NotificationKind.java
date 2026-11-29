package io.github.mamir1998.commerceflow.notification.domain;

import java.util.UUID;

/** Which terminal order outcome a notification reports. One notification per order and kind. */
public enum NotificationKind {
  ORDER_CONFIRMED,
  ORDER_FAILED,
  ORDER_NEEDS_REVIEW;

  /** Operators receive failure and review notices; the facts carry no customer reference. */
  public static final String OPERATIONS_RECIPIENT = "operations@example.invalid";

  /** Business key that makes recording idempotent across redeliveries and re-publications. */
  public String keyFor(UUID orderId) {
    return orderId + ":" + name();
  }
}
