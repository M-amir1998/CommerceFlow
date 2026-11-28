package io.github.mamir1998.commerceflow.inventory.domain;

/**
 * Stock of one SKU. {@code onHand} is physically in the warehouse; {@code reserved} is promised to
 * orders that have not been committed yet. Invariant: {@code 0 <= reserved <= onHand}, so {@link
 * #available()} is never negative.
 */
public record StockLevel(int onHand, int reserved) {

  public StockLevel {
    if (onHand < 0 || reserved < 0 || reserved > onHand) {
      throw new IllegalStateException(
          "Invalid stock level onHand=" + onHand + " reserved=" + reserved);
    }
  }

  public int available() {
    return onHand - reserved;
  }

  public boolean canReserve(int quantity) {
    return quantity > 0 && quantity <= available();
  }
}
