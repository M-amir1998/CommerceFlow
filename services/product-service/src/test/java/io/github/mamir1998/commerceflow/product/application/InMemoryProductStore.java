package io.github.mamir1998.commerceflow.product.application;

import io.github.mamir1998.commerceflow.product.domain.Product;
import io.github.mamir1998.commerceflow.product.domain.Sku;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Test fake for {@link ProductStore}. It mirrors the contract (duplicate SKU, version check and
 * increment) but not PostgreSQL behaviour such as locking; those are covered by the *IT tests.
 */
final class InMemoryProductStore implements ProductStore {

  private final Map<UUID, Product> rows = new LinkedHashMap<>();

  @Override
  public Optional<Product> findById(UUID id) {
    return Optional.ofNullable(rows.get(id)).map(InMemoryProductStore::copy);
  }

  @Override
  public Optional<Product> findBySku(Sku sku) {
    return rows.values().stream()
        .filter(p -> p.sku().equals(sku))
        .findFirst()
        .map(InMemoryProductStore::copy);
  }

  @Override
  public List<Product> findBySkus(List<Sku> skus) {
    return rows.values().stream()
        .filter(p -> skus.contains(p.sku()))
        .map(InMemoryProductStore::copy)
        .toList();
  }

  @Override
  public Product insert(Product product) {
    if (findBySku(product.sku()).isPresent()) {
      throw new DuplicateSkuException(product.sku());
    }
    rows.put(product.id(), copy(product));
    return copy(product);
  }

  @Override
  public Product update(Product product, long expectedVersion) {
    Product stored = rows.get(product.id());
    if (stored == null || stored.version() != expectedVersion) {
      throw new StaleVersionException(product.id(), expectedVersion);
    }
    Product next = withVersion(product, expectedVersion + 1);
    rows.put(product.id(), next);
    return copy(next);
  }

  @Override
  public PageResult<Product> search(ProductSearch search) {
    List<Product> matching = new ArrayList<>();
    for (Product p : rows.values()) {
      if (search.status().map(s -> s == p.status()).orElse(true)
          && search.skuPrefix().map(pre -> p.sku().value().startsWith(pre)).orElse(true)
          && search.minPriceMinor().map(min -> p.price().minorUnits() >= min).orElse(true)
          && search.maxPriceMinor().map(max -> p.price().minorUnits() <= max).orElse(true)) {
        matching.add(p);
      }
    }
    matching.sort(Comparator.comparing(p -> p.sku().value()));
    int from = (int) Math.min(search.offset(), matching.size());
    int to = Math.min(from + search.size(), matching.size());
    return new PageResult<>(
        matching.subList(from, to), search.page(), search.size(), matching.size());
  }

  int size() {
    return rows.size();
  }

  private static Product copy(Product p) {
    return withVersion(p, p.version());
  }

  private static Product withVersion(Product p, long version) {
    return Product.restore(
        p.id(), p.sku(), p.name(), p.price(), p.status(), version, p.createdAt(), p.updatedAt());
  }
}
