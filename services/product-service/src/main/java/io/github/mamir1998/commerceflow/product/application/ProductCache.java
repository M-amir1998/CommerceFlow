package io.github.mamir1998.commerceflow.product.application;

import io.github.mamir1998.commerceflow.product.domain.Product;
import java.util.Optional;
import java.util.UUID;

/**
 * Optional read cache for single products (cache-aside). PostgreSQL stays the only source of truth:
 * every method must tolerate the cache being slow, unavailable or empty, and must never throw.
 * Implementations bound how stale an entry can get with a TTL.
 */
public interface ProductCache {

  /** The cached product, or empty on a miss, an unreadable entry or an unavailable cache. */
  Optional<Product> get(UUID id);

  /** Stores the product as read from the database. Failures are swallowed and counted. */
  void put(Product product);

  /** Removes the entry after a committed change. Failures are swallowed and counted. */
  void evict(UUID id);

  /** A cache that never holds anything: used when caching is disabled. */
  ProductCache NONE =
      new ProductCache() {
        @Override
        public Optional<Product> get(UUID id) {
          return Optional.empty();
        }

        @Override
        public void put(Product product) {
          // nothing cached
        }

        @Override
        public void evict(UUID id) {
          // nothing cached
        }
      };
}
