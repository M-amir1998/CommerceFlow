package io.github.mamir1998.commerceflow.product.application;

import io.github.mamir1998.commerceflow.product.application.ProductCommands.CreateProduct;
import io.github.mamir1998.commerceflow.product.application.ProductCommands.UpdateProduct;
import io.github.mamir1998.commerceflow.product.domain.Money;
import io.github.mamir1998.commerceflow.product.domain.Product;
import io.github.mamir1998.commerceflow.product.domain.Sku;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Catalog use cases. Each public method is one database transaction (READ COMMITTED, the PostgreSQL
 * default). Concurrency control:
 *
 * <ul>
 *   <li>Lost updates are prevented by optimistic locking: callers pass the version they read, and
 *       the store's {@code UPDATE ... WHERE version = ?} fails if anyone changed the row since.
 *   <li>Duplicate SKUs are prevented by a unique constraint, not by the pre-check alone (two
 *       concurrent creates can both pass a pre-check).
 * </ul>
 *
 * <p>This bean is a stateless singleton: all state lives in method parameters and the database, so
 * it is safe to call from many request threads at once.
 */
@Service
public class ProductCatalogService {

  private final ProductStore store;
  private final CatalogProperties properties;
  private final Clock clock;
  private final IdGenerator ids;

  public ProductCatalogService(
      ProductStore store, CatalogProperties properties, Clock clock, IdGenerator ids) {
    this.store = store;
    this.properties = properties;
    this.clock = clock;
    this.ids = ids;
  }

  @Transactional
  public Product create(CreateProduct command) {
    Sku sku = Sku.of(command.sku());
    Money price = supportedMoney(command.priceMinor(), command.currency());
    if (store.findBySku(sku).isPresent()) {
      throw new DuplicateSkuException(sku);
    }
    Product product = Product.create(ids.newId(), sku, command.name(), price, now());
    return store.insert(product);
  }

  @Transactional
  public Product update(UUID id, long expectedVersion, UpdateProduct command) {
    Product product = loadForChange(id, expectedVersion);
    Instant now = now();
    product.rename(command.name(), now);
    product.changePrice(supportedMoney(command.priceMinor(), command.currency()), now);
    return store.update(product, expectedVersion);
  }

  /**
   * Deactivates a product. Repeating the call is harmless: an already-inactive product is returned
   * unchanged, without bumping its version.
   */
  @Transactional
  public Product deactivate(UUID id, long expectedVersion) {
    Product product = loadForChange(id, expectedVersion);
    return product.deactivate(now()) ? store.update(product, expectedVersion) : product;
  }

  @Transactional
  public Product activate(UUID id, long expectedVersion) {
    Product product = loadForChange(id, expectedVersion);
    return product.activate(now()) ? store.update(product, expectedVersion) : product;
  }

  @Transactional(readOnly = true)
  public Product get(UUID id) {
    return store.findById(id).orElseThrow(() -> new ProductNotFoundException("id " + id));
  }

  @Transactional(readOnly = true)
  public Product getBySku(String rawSku) {
    Sku sku = Sku.of(rawSku);
    return store.findBySku(sku).orElseThrow(() -> new ProductNotFoundException("SKU " + sku));
  }

  @Transactional(readOnly = true)
  public PageResult<Product> search(ProductSearch search) {
    return store.search(search);
  }

  private Product loadForChange(UUID id, long expectedVersion) {
    Product product = get(id);
    // Fast path: reject a stale If-Match before doing any work. The store re-checks atomically
    // in its UPDATE, which covers a concurrent change between this read and the write.
    if (product.version() != expectedVersion) {
      throw new StaleVersionException(id, expectedVersion);
    }
    return product;
  }

  private Money supportedMoney(long minorUnits, String currencyCode) {
    if (!properties.currency().equals(currencyCode)) {
      throw new UnsupportedCurrencyException(currencyCode, properties.currency());
    }
    return Money.ofMinor(minorUnits, currencyCode);
  }

  /** Truncated to microseconds, the precision PostgreSQL stores, so responses match later reads. */
  private Instant now() {
    return clock.instant().truncatedTo(ChronoUnit.MICROS);
  }
}
