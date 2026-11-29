package io.github.mamir1998.commerceflow.product.adapter.out.cache;

import io.github.mamir1998.commerceflow.product.application.ProductCache;
import io.github.mamir1998.commerceflow.product.application.ProductChanged;
import io.github.mamir1998.commerceflow.product.domain.Money;
import io.github.mamir1998.commerceflow.product.domain.Product;
import io.github.mamir1998.commerceflow.product.domain.ProductStatus;
import io.github.mamir1998.commerceflow.product.domain.Sku;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.event.TransactionalEventListener;
import tools.jackson.databind.json.JsonMapper;

/**
 * Redis cache-aside for single products.
 *
 * <ul>
 *   <li><b>Keys</b> are namespaced and versioned: {@code cf:catalog:product:v1:<uuid>}. A change to
 *       the cached format bumps the version, so old entries are ignored rather than misread.
 *   <li><b>Every entry has a TTL</b>, which bounds memory and staleness.
 *   <li><b>Failures never reach the caller.</b> A Redis error or timeout counts as a miss, and the
 *       read goes to PostgreSQL. A circuit breaker stops calling Redis after repeated failures, so
 *       an outage costs one short timeout per request only until the breaker opens.
 *   <li><b>Invalidation</b> happens after commit ({@link TransactionalEventListener}), so a
 *       rolled-back change never evicts. If the eviction itself fails, the entry stays stale until
 *       its TTL expires. This is counted, logged and documented, not hidden.
 * </ul>
 *
 * <p>Metric {@code catalog.cache.requests} with tag {@code result} = hit, miss, error, bypass
 * (breaker open) or corrupt; {@code catalog.cache.evictions} with {@code result} = ok or error.
 */
public class RedisProductCache implements ProductCache {

  static final String KEY_PREFIX = "cf:catalog:product:v1:";
  private static final int FORMAT = 1;
  private static final Logger log = LoggerFactory.getLogger(RedisProductCache.class);

  private final StringRedisTemplate redis;
  private final JsonMapper json;
  private final CircuitBreaker breaker;
  private final Duration ttl;
  private final Counter hit;
  private final Counter miss;
  private final Counter error;
  private final Counter bypass;
  private final Counter corrupt;
  private final Counter evicted;
  private final Counter evictionFailed;

  public RedisProductCache(
      StringRedisTemplate redis,
      JsonMapper json,
      CircuitBreaker breaker,
      Duration ttl,
      MeterRegistry meters) {
    this.redis = redis;
    this.json = json;
    this.breaker = breaker;
    this.ttl = ttl;
    this.hit = requests(meters, "hit");
    this.miss = requests(meters, "miss");
    this.error = requests(meters, "error");
    this.bypass = requests(meters, "bypass");
    this.corrupt = requests(meters, "corrupt");
    this.evicted = evictions(meters, "ok");
    this.evictionFailed = evictions(meters, "error");
  }

  /** The cached form. {@code v} is the format version; anything else is treated as a miss. */
  record CachedProduct(
      int v,
      UUID id,
      String sku,
      String name,
      long priceMinor,
      String currency,
      String status,
      long version,
      Instant createdAt,
      Instant updatedAt) {}

  @Override
  public Optional<Product> get(UUID id) {
    Optional<String> raw;
    try {
      raw = breaker.executeSupplier(() -> Optional.ofNullable(redis.opsForValue().get(key(id))));
    } catch (CallNotPermittedException open) {
      bypass.increment();
      return Optional.empty();
    } catch (RuntimeException e) {
      error.increment();
      log.debug("Cache read failed for product {}: {}", id, e.getClass().getSimpleName());
      return Optional.empty();
    }
    if (raw.isEmpty()) {
      miss.increment();
      return Optional.empty();
    }
    try {
      CachedProduct c = json.readValue(raw.get(), CachedProduct.class);
      if (c.v() != FORMAT || !id.equals(c.id())) {
        throw new IllegalStateException("unexpected cache format");
      }
      Product product =
          Product.restore(
              c.id(),
              Sku.of(c.sku()),
              c.name(),
              Money.ofMinor(c.priceMinor(), c.currency()),
              ProductStatus.valueOf(c.status()),
              c.version(),
              c.createdAt(),
              c.updatedAt());
      hit.increment();
      return Optional.of(product);
    } catch (RuntimeException unreadable) {
      // Never serve something we cannot read: count it, drop it, read the database instead.
      corrupt.increment();
      evict(id);
      return Optional.empty();
    }
  }

  @Override
  public void put(Product p) {
    String value =
        json.writeValueAsString(
            new CachedProduct(
                FORMAT,
                p.id(),
                p.sku().value(),
                p.name(),
                p.price().minorUnits(),
                p.price().currency().getCurrencyCode(),
                p.status().name(),
                p.version(),
                p.createdAt(),
                p.updatedAt()));
    try {
      breaker.executeRunnable(() -> redis.opsForValue().set(key(p.id()), value, ttl));
    } catch (RuntimeException e) {
      // Already counted on the read side; a failed fill only means the next read misses again.
      log.debug("Cache fill failed for product {}: {}", p.id(), e.getClass().getSimpleName());
    }
  }

  /**
   * Eviction bypasses the breaker on purpose: when Redis is back but the breaker is still open, a
   * skipped eviction would leave a stale entry for a full TTL.
   */
  @Override
  public void evict(UUID id) {
    try {
      redis.delete(key(id));
      evicted.increment();
    } catch (RuntimeException e) {
      evictionFailed.increment();
      log.warn(
          "Cache eviction failed for product {} ({}); entry may be stale for up to {}",
          id,
          e.getClass().getSimpleName(),
          ttl);
    }
  }

  @TransactionalEventListener
  public void onCommittedChange(ProductChanged changed) {
    evict(changed.productId());
  }

  static String key(UUID id) {
    return KEY_PREFIX + id;
  }

  private static Counter requests(MeterRegistry meters, String result) {
    return Counter.builder("catalog.cache.requests").tag("result", result).register(meters);
  }

  private static Counter evictions(MeterRegistry meters, String result) {
    return Counter.builder("catalog.cache.evictions").tag("result", result).register(meters);
  }
}
