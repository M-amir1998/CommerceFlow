package io.github.mamir1998.commerceflow.order.application;

import io.github.mamir1998.commerceflow.order.domain.Money;
import io.github.mamir1998.commerceflow.order.domain.Sku;
import java.util.List;
import java.util.Map;

/**
 * Port to the product catalog: current price, version and availability of SKUs. The HTTP adapter
 * calls product-service with strict timeouts. It is always called <em>outside</em> any database
 * transaction, so a slow catalog can never hold a connection or a lock.
 */
public interface CatalogPort {

  /**
   * @return a quote per SKU known to the catalog; unknown SKUs are absent
   * @throws CatalogUnavailableException if the catalog cannot answer in time
   */
  Map<Sku, PriceQuote> quote(List<Sku> skus);

  /**
   * @param active whether the product may be added to new orders
   * @param version the catalog's optimistic-locking version, kept on the order line for audit
   */
  record PriceQuote(Sku sku, Money price, long version, boolean active) {}

  /** The catalog did not answer, or answered with an unexpected error. Retryable by the client. */
  class CatalogUnavailableException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public CatalogUnavailableException(String message, Throwable cause) {
      super(message, cause);
    }
  }
}
