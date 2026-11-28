package io.github.mamir1998.commerceflow.inventory.application;

import io.github.mamir1998.commerceflow.inventory.domain.Sku;

/** Exceptions for synchronous admin operations (reservation commands return results instead). */
public final class InventoryExceptions {

  private InventoryExceptions() {}

  /** No stock record exists for the SKU. */
  public static final class StockItemNotFoundException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public StockItemNotFoundException(Sku sku) {
      super("No stock record for SKU " + sku);
    }
  }

  /** An adjustment would make on-hand negative, smaller than reserved, or exceed the bound. */
  public static final class StockAdjustmentRejectedException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public StockAdjustmentRejectedException(Sku sku, int delta) {
      super(
          "Changing on-hand of "
              + sku
              + " by "
              + delta
              + " would leave it below reserved, negative, or above the allowed maximum");
    }
  }

  /** A reservation deadline is in the past or further away than allowed. */
  public static final class InvalidDeadlineException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public InvalidDeadlineException(String message) {
      super(message);
    }
  }
}
