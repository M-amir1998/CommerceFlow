package io.github.mamir1998.commerceflow.product.application;

import io.github.mamir1998.commerceflow.product.domain.Product;
import io.github.mamir1998.commerceflow.product.domain.Sku;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Port (interface) through which the application layer stores products. The PostgreSQL adapter
 * implements it; unit tests use an in-memory fake. All methods must be called inside a transaction
 * started by {@link ProductCatalogService}.
 */
public interface ProductStore {

  Optional<Product> findById(UUID id);

  Optional<Product> findBySku(Sku sku);

  /** Products for the given SKUs, in one query; unknown SKUs are simply absent. */
  List<Product> findBySkus(List<Sku> skus);

  /**
   * Inserts a new product.
   *
   * @throws DuplicateSkuException if another product already uses the SKU (also under a race,
   *     enforced by a unique constraint)
   */
  Product insert(Product product);

  /**
   * Writes the product's mutable fields if the stored version still equals {@code expectedVersion}.
   *
   * @return the product as stored, with its new version
   * @throws StaleVersionException if another transaction changed the product in the meantime
   */
  Product update(Product product, long expectedVersion);

  PageResult<Product> search(ProductSearch search);
}
