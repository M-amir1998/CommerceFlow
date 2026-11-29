package io.github.mamir1998.commerceflow.order.application;

import java.util.List;
import java.util.UUID;

/** Expected, client-facing order failures. The web adapter maps each to a problem response. */
public final class OrderExceptions {

  private OrderExceptions() {}

  /** Same Idempotency-Key, different request body: the client reused a key by mistake. 409. */
  public static final class IdempotencyConflictException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public IdempotencyConflictException() {
      super("This Idempotency-Key was already used for a different order request");
    }
  }

  /** One or more SKUs are unknown, inactive or priced in another currency. 422. */
  public static final class ProductsUnavailableException extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final List<String> skus;

    public ProductsUnavailableException(List<String> skus) {
      super("Some products cannot be ordered: " + String.join(", ", skus));
      this.skus = List.copyOf(skus);
    }

    public List<String> skus() {
      return skus;
    }
  }

  /** The order does not exist, or the requester may not see it (indistinguishable on purpose). */
  public static final class OrderNotFoundException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public OrderNotFoundException(UUID orderId) {
      super("Order " + orderId + " not found");
    }
  }

  public static final class InvalidCursorException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public InvalidCursorException() {
      super("The page cursor is invalid; start again without one");
    }
  }

  public static final class InvalidPageSizeException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public InvalidPageSizeException(int max) {
      super("limit must be between 1 and " + max);
    }
  }
}
