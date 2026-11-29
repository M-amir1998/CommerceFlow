package io.github.mamir1998.commerceflow.product.application;

import io.github.mamir1998.commerceflow.product.domain.Product;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Public single-product reads through the cache (cache-aside): try the cache, on a miss read
 * PostgreSQL in its own short read-only transaction, then fill the cache. No transaction is open
 * while the cache is called.
 *
 * <p>Only the public product page uses this. Admin reads need the current version for {@code
 * If-Match}, and the order service's price lookup must never price an order from a stale entry, so
 * both read PostgreSQL directly.
 *
 * <p>Known staleness window: a reader that loaded the old row just before a change commits can put
 * it back after the eviction. The TTL bounds that window; see docs/architecture/caching.md.
 */
@Service
public class CachedProductReader {

  private final ProductCatalogService catalog;
  private final ProductCache cache;

  public CachedProductReader(ProductCatalogService catalog, ProductCache cache) {
    this.catalog = catalog;
    this.cache = cache;
  }

  public Product get(UUID id) {
    return cache
        .get(id)
        .orElseGet(
            () -> {
              Product product = catalog.get(id);
              cache.put(product);
              return product;
            });
  }
}
