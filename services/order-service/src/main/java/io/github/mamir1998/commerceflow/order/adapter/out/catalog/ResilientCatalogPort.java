package io.github.mamir1998.commerceflow.order.adapter.out.catalog;

import io.github.mamir1998.commerceflow.order.application.CatalogPort;
import io.github.mamir1998.commerceflow.order.domain.Sku;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.util.List;
import java.util.Map;

/**
 * Guards the catalog price lookup, which runs on a request thread during checkout.
 *
 * <ul>
 *   <li><b>Bulkhead</b> (semaphore, no waiting): at most N lookups run at once. A slow catalog can
 *       then hold N request threads, not all of Tomcat's, and every other API keeps working.
 *   <li><b>Circuit breaker</b>: after repeated failures, lookups fail at once instead of each
 *       waiting for its timeout. After the open period, a few trial calls decide whether to close.
 * </ul>
 *
 * <p>Both rejections surface as {@link CatalogUnavailableException}, the same 503 {@code
 * CATALOG_UNAVAILABLE} the client sees for a timeout. No order is created, and the client may retry
 * with the same Idempotency-Key. {@code Retry-After} says when: the breaker's open period, or 1 s.
 * Deliberately <em>no retry</em> here (see {@link HttpCatalogClient}).
 */
public class ResilientCatalogPort implements CatalogPort {

  private final CatalogPort delegate;
  private final CircuitBreaker breaker;
  private final Bulkhead bulkhead;

  public ResilientCatalogPort(CatalogPort delegate, CircuitBreaker breaker, Bulkhead bulkhead) {
    this.delegate = delegate;
    this.breaker = breaker;
    this.bulkhead = bulkhead;
  }

  @Override
  public Map<Sku, PriceQuote> quote(List<Sku> skus) {
    try {
      // Bulkhead outside the breaker: a rejected call never counts as a catalog failure.
      return Bulkhead.decorateSupplier(
              bulkhead, CircuitBreaker.decorateSupplier(breaker, () -> delegate.quote(skus)))
          .get();
    } catch (CallNotPermittedException open) {
      // The breaker does not expose the time left; its open period is the upper bound.
      long openForMillis =
          breaker.getCircuitBreakerConfig().getWaitIntervalFunctionInOpenState().apply(1);
      throw new CatalogUnavailableException(
          "Catalog circuit breaker is open", open, Math.ceilDiv(openForMillis, 1000));
    } catch (BulkheadFullException full) {
      throw new CatalogUnavailableException("Too many concurrent catalog lookups", full, 1);
    }
  }
}
