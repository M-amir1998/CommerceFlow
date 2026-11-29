package io.github.mamir1998.commerceflow.contracts.events;

import static io.github.mamir1998.commerceflow.contracts.events.Require.isoCurrency;
import static io.github.mamir1998.commerceflow.contracts.events.Require.nonEmpty;
import static io.github.mamir1998.commerceflow.contracts.events.Require.positive;
import static io.github.mamir1998.commerceflow.contracts.events.Require.present;
import static io.github.mamir1998.commerceflow.contracts.events.Require.text;

import java.util.List;
import java.util.UUID;

/** Facts published by order-service on {@link Topics#ORDER_EVENTS}, schema version 1. */
public final class OrderMessages {

  private OrderMessages() {}

  public record Line(String sku, int quantity, long unitPriceMinor) {
    public Line {
      text(sku, "sku");
      positive(quantity, "quantity");
      positive(unitPriceMinor, "unitPriceMinor");
    }
  }

  /** An order was accepted and stored in PENDING. Carries no customer identity. */
  public record OrderPlaced(UUID orderId, List<Line> lines, long totalMinor, String currency) {
    public OrderPlaced {
      present(orderId, "orderId");
      lines = nonEmpty(lines, "lines");
      positive(totalMinor, "totalMinor");
      isoCurrency(currency);
    }
  }

  /**
   * The order is confirmed: payment captured, stock committed.
   *
   * @param customerRef opaque customer identifier (OIDC subject) so the notification worker can
   *     address the customer; never an email address or name
   */
  public record OrderConfirmed(UUID orderId, String customerRef, long totalMinor, String currency) {
    public OrderConfirmed {
      present(orderId, "orderId");
      text(customerRef, "customerRef");
      positive(totalMinor, "totalMinor");
      isoCurrency(currency);
    }
  }

  /** The order failed and every side effect (stock, payment) was undone. */
  public record OrderFailed(UUID orderId, String reason) {
    public OrderFailed {
      present(orderId, "orderId");
      text(reason, "reason");
    }
  }

  /** The order needs an operator: some outcome could not be confirmed automatically. */
  public record OrderNeedsReview(UUID orderId, String reason) {
    public OrderNeedsReview {
      present(orderId, "orderId");
      text(reason, "reason");
    }
  }
}
