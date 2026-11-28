package io.github.mamir1998.commerceflow.inventory.domain;

/**
 * Why a reservation was rejected. Rejections are durable, so a retried request gets the same
 * answer.
 */
public enum RejectReason {
  /** At least one line asked for more than is available. */
  INSUFFICIENT_STOCK,
  /** At least one SKU has no stock record. */
  UNKNOWN_SKU
}
