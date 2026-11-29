package io.github.mamir1998.commerceflow.order.support;

import io.github.mamir1998.commerceflow.order.application.CatalogPort;
import io.github.mamir1998.commerceflow.order.domain.Money;
import io.github.mamir1998.commerceflow.order.domain.Sku;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * In-memory catalog for order-service integration tests (the real HTTP client is tested against
 * WireMock in {@code HttpCatalogClientTest}). Thread-safe; can simulate an outage.
 */
public final class StubCatalog implements CatalogPort {

  private final Map<Sku, PriceQuote> products = new ConcurrentHashMap<>();
  private final AtomicBoolean down = new AtomicBoolean();
  private final AtomicInteger calls = new AtomicInteger();

  public void put(String sku, long priceMinor, boolean active) {
    Sku s = Sku.of(sku);
    products.put(s, new PriceQuote(s, Money.ofMinor(priceMinor, "EUR"), 1, active));
  }

  public void reset() {
    products.clear();
    down.set(false);
    calls.set(0);
  }

  public void setDown(boolean value) {
    down.set(value);
  }

  public int calls() {
    return calls.get();
  }

  @Override
  public Map<Sku, PriceQuote> quote(List<Sku> skus) {
    calls.incrementAndGet();
    if (down.get()) {
      throw new CatalogUnavailableException("stubbed outage", null);
    }
    Map<Sku, PriceQuote> result = new ConcurrentHashMap<>();
    for (Sku sku : skus) {
      PriceQuote q = products.get(sku);
      if (q != null) {
        result.put(sku, q);
      }
    }
    return result;
  }
}
