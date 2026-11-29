package io.github.mamir1998.commerceflow.order.domain;

import java.util.Objects;

/**
 * One order line with its price snapshot. The unit price and the catalog version are frozen when
 * the order is placed; later catalog changes never touch an existing order.
 *
 * @param catalogVersion the product's version when the price was read, for auditability
 */
public record OrderLine(Sku sku, int quantity, Money unitPrice, long catalogVersion) {

  public static final int MAX_QUANTITY = 100;

  public OrderLine {
    Objects.requireNonNull(sku, "sku");
    Objects.requireNonNull(unitPrice, "unitPrice");
    if (quantity < 1 || quantity > MAX_QUANTITY) {
      throw new DomainValidationException(
          "Quantity for " + sku + " must be between 1 and " + MAX_QUANTITY);
    }
    if (!unitPrice.isPositive()) {
      throw new DomainValidationException("Unit price for " + sku + " must be positive");
    }
  }

  public Money lineTotal() {
    return unitPrice.times(quantity);
  }
}
