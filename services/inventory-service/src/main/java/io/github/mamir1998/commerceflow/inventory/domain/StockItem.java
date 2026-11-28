package io.github.mamir1998.commerceflow.inventory.domain;

import java.time.Instant;
import java.util.Objects;

/** Snapshot of one SKU's stock as stored. */
public record StockItem(Sku sku, StockLevel level, long version, Instant updatedAt) {

  public StockItem {
    Objects.requireNonNull(sku, "sku");
    Objects.requireNonNull(level, "level");
    Objects.requireNonNull(updatedAt, "updatedAt");
  }
}
