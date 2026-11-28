package io.github.mamir1998.commerceflow.inventory.domain;

import java.util.Objects;

/**
 * One SKU and quantity inside a reservation.
 *
 * @param sku the stock keeping unit
 * @param quantity units requested, 1 to {@value #MAX_QUANTITY}
 */
public record ReservationLine(Sku sku, int quantity) {

  public static final int MAX_QUANTITY = 1000;

  public ReservationLine {
    Objects.requireNonNull(sku, "sku");
    if (quantity < 1 || quantity > MAX_QUANTITY) {
      throw new DomainValidationException(
          "Quantity for " + sku + " must be between 1 and " + MAX_QUANTITY);
    }
  }
}
