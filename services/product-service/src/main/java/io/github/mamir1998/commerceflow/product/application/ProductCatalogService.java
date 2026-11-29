package io.github.mamir1998.commerceflow.product.application;

import io.github.mamir1998.commerceflow.product.application.ProductCommands.CreateProduct;
import io.github.mamir1998.commerceflow.product.application.ProductCommands.UpdateProduct;
import io.github.mamir1998.commerceflow.product.domain.Money;
import io.github.mamir1998.commerceflow.product.domain.Product;
import io.github.mamir1998.commerceflow.product.domain.Sku;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.springframework.context.ApplicationEventPublisher;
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
 * <p>Every committed change publishes {@link ProductChanged} (used to evict the read cache after
 * commit).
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
  private final ApplicationEventPublisher events;

  public ProductCatalogService(
      ProductStore store,
      CatalogProperties properties,
      Clock clock,
      IdGenerator ids,
      ApplicationEventPublisher events) {
    this.store = store;
    this.properties = properties;
    this.clock = clock;
    this.ids = ids;
    this.events = events;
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
    return changed(store.update(product, expectedVersion));
  }

  /**
   * Deactivates a product. Repeating the call is harmless: an already-inactive product is returned
   * unchanged, without bumping its version.
   */
  @Transactional
  public Product deactivate(UUID id, long expectedVersion) {
    Product product = loadForChange(id, expectedVersion);
    return product.deactivate(now()) ? changed(store.update(product, expectedVersion)) : product;
  }

  @Transactional
  public Product activate(UUID id, long expectedVersion) {
    Product product = loadForChange(id, expectedVersion);
    return product.activate(now()) ? changed(store.update(product, expectedVersion)) : product;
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

  /** Maximum SKUs per {@link #lookup} call, which bounds the query and the response size. */
  public static final int MAX_LOOKUP_SKUS = 50;

  /**
   * Current price, version and status for up to {@value #MAX_LOOKUP_SKUS} SKUs in one query. Used
   * by the order service to snapshot prices; inactive products are returned with their status so
   * the caller can decide, and unknown SKUs are omitted.
   */
  @Transactional(readOnly = true)
  public List<Product> lookup(List<String> rawSkus) {
    if (rawSkus.isEmpty() || rawSkus.size() > MAX_LOOKUP_SKUS) {
      throw new InvalidQueryException("skus", "must list 1 to " + MAX_LOOKUP_SKUS + " SKUs");
    }
    return store.findBySkus(rawSkus.stream().map(Sku::of).distinct().toList());
  }

  @Transactional(readOnly = true)
  public PageResult<Product> search(ProductSearch search) {
    return store.search(search);
  }

  private Product changed(Product stored) {
    events.publishEvent(new ProductChanged(stored.id()));
    return stored;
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
