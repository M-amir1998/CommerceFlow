package io.github.mamir1998.commerceflow.product.adapter.out.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import io.github.mamir1998.commerceflow.product.PostgresIntegrationTest;
import io.github.mamir1998.commerceflow.product.application.CachedProductReader;
import io.github.mamir1998.commerceflow.product.application.ProductCatalogService;
import io.github.mamir1998.commerceflow.product.application.ProductCommands.CreateProduct;
import io.github.mamir1998.commerceflow.product.application.ProductCommands.UpdateProduct;
import io.github.mamir1998.commerceflow.product.application.StaleVersionException;
import io.github.mamir1998.commerceflow.product.domain.Product;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Cache-aside against real Redis and PostgreSQL: hits avoid the database, committed changes evict,
 * rolled-back changes do not, unreadable entries are dropped, a Redis outage degrades to the
 * database behind a circuit breaker, and staleness is visible and bounded by the TTL.
 */
@TestPropertySource(
    properties = {
      "commerceflow.catalog.cache.enabled=true",
      "commerceflow.catalog.cache.ttl=3s",
      "commerceflow.catalog.cache.breaker-open-for=1s"
    })
class ProductCacheIT extends PostgresIntegrationTest {

  /** Same version as compose.yaml (digest pinned there). */
  @ServiceConnection(name = "redis")
  static final GenericContainer<?> REDIS =
      new GenericContainer<>(DockerImageName.parse("redis:8.12.0-alpine")).withExposedPorts(6379);

  static {
    REDIS.start();
  }

  @Autowired private ProductCatalogService catalog;
  @Autowired private CachedProductReader reader;
  @Autowired private StringRedisTemplate redis;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private MeterRegistry meters;
  @Autowired private CircuitBreakerRegistry breakers;

  @BeforeEach
  void closedBreaker() {
    breaker().reset();
  }

  @AfterEach
  void redisRunning() {
    if (paused()) {
      DockerClientFactory.instance().client().unpauseContainerCmd(REDIS.getContainerId()).exec();
    }
  }

  @Test
  void aMissFillsTheCacheWithATtlAndTheNextReadDoesNotTouchTheDatabase() {
    Product mug = create();
    double hits = count("catalog.cache.requests", "hit");

    assertThat(reader.get(mug.id()).name()).isEqualTo("Blue mug");
    Long ttl = redis.getExpire(RedisProductCache.key(mug.id()));
    assertThat(ttl).isBetween(1L, 3L);

    // Change the row behind the service's back: no eviction. A hit must still show the old name,
    // which proves the database was not read (and shows exactly what "stale" means).
    renameInDatabaseOnly(mug.id(), "Changed directly");
    assertThat(reader.get(mug.id()).name()).isEqualTo("Blue mug");
    assertThat(count("catalog.cache.requests", "hit")).isEqualTo(hits + 1);

    // The TTL bounds that staleness.
    await()
        .atMost(Duration.ofSeconds(6))
        .until(() -> reader.get(mug.id()).name().equals("Changed directly"));
  }

  @Test
  void aCommittedChangeEvictsAndARolledBackOneDoesNot() {
    Product mug = create();
    reader.get(mug.id());
    String key = RedisProductCache.key(mug.id());
    assertThat(redis.hasKey(key)).isTrue();

    assertThatThrownBy(
            () -> catalog.update(mug.id(), 99, new UpdateProduct("Stale write", 1299, "EUR")))
        .isInstanceOf(StaleVersionException.class);
    assertThat(redis.hasKey(key)).as("rolled back: nothing to evict").isTrue();

    catalog.update(mug.id(), mug.version(), new UpdateProduct("Red mug", 1499, "EUR"));
    assertThat(redis.hasKey(key)).as("evicted after commit").isFalse();
    Product read = reader.get(mug.id());
    assertThat(read.name()).isEqualTo("Red mug");
    assertThat(read.price().minorUnits()).isEqualTo(1499);
    assertThat(read.version()).isEqualTo(mug.version() + 1);
  }

  @Test
  void anUnreadableEntryIsDroppedAndTheDatabaseAnswers() {
    Product mug = create();
    redis.opsForValue().set(RedisProductCache.key(mug.id()), "{not json", Duration.ofSeconds(3));
    double corrupt = count("catalog.cache.requests", "corrupt");

    assertThat(reader.get(mug.id()).name()).isEqualTo("Blue mug");
    assertThat(count("catalog.cache.requests", "corrupt")).isEqualTo(corrupt + 1);
    assertThat(redis.opsForValue().get(RedisProductCache.key(mug.id()))).contains("\"v\":1");
  }

  @Test
  void aRedisOutageDegradesToTheDatabaseAndTheBreakerSkipsRedisUntilItRecovers() {
    Product mug = create();
    pause();

    // Each read first waits for the 250 ms command timeout, then answers from PostgreSQL.
    for (int i = 0; i < 5; i++) {
      assertThat(reader.get(mug.id()).name()).isEqualTo("Blue mug");
    }
    assertThat(breaker().getState()).isEqualTo(CircuitBreaker.State.OPEN);

    // Open: Redis is skipped entirely, so reads cost only the database round trip.
    double bypass = count("catalog.cache.requests", "bypass");
    long start = System.nanoTime();
    for (int i = 0; i < 10; i++) {
      assertThat(reader.get(mug.id()).name()).isEqualTo("Blue mug");
    }
    assertThat(Duration.ofNanos(System.nanoTime() - start))
        .as("10 reads without waiting for Redis timeouts (10 x 250 ms otherwise)")
        .isLessThan(Duration.ofMillis(1500));
    assertThat(count("catalog.cache.requests", "bypass")).isEqualTo(bypass + 10);

    unpause();
    // After breaker-open-for (1 s) two successful trial calls close it again.
    await()
        .atMost(Duration.ofSeconds(10))
        .pollInterval(Duration.ofMillis(200))
        .until(
            () -> {
              reader.get(mug.id());
              return breaker().getState() == CircuitBreaker.State.CLOSED;
            });
  }

  /**
   * Redis refuses the DEL (an ACL denies it), so the eviction really fails. Pausing Redis would not
   * do: a timed-out DEL already sits in the socket and is applied when Redis resumes.
   */
  @Test
  void aFailedEvictionLeavesAStaleEntryForAtMostTheTtl() throws Exception {
    Product mug = create();
    reader.get(mug.id());
    double failedEvictions = count("catalog.cache.evictions", "error");

    acl("-del");
    try {
      catalog.update(
          mug.id(), mug.version(), new UpdateProduct("Renamed while DEL fails", 1299, "EUR"));
    } finally {
      acl("+del");
    }
    assertThat(count("catalog.cache.evictions", "error")).isEqualTo(failedEvictions + 1);

    // The change is committed in PostgreSQL, but the old entry survived: it is served stale.
    assertThat(reader.get(mug.id()).name()).isEqualTo("Blue mug");
    await()
        .atMost(Duration.ofSeconds(6))
        .until(() -> reader.get(mug.id()).name().equals("Renamed while DEL fails"));
  }

  private Product create() {
    String sku = "CACHE-" + Integer.toHexString(ThreadLocalRandom.current().nextInt(1 << 24));
    return catalog.create(new CreateProduct(sku, "Blue mug", 1299, "EUR"));
  }

  private void renameInDatabaseOnly(UUID id, String name) {
    assertThat(jdbc.update("UPDATE product SET name = ? WHERE id = ?", name, id)).isEqualTo(1);
  }

  private CircuitBreaker breaker() {
    return breakers.circuitBreaker("catalog-cache");
  }

  private double count(String name, String result) {
    var counter = meters.find(name).tag("result", result).counter();
    return counter == null ? 0 : counter.count();
  }

  private static void acl(String rule) throws Exception {
    var result = REDIS.execInContainer("redis-cli", "ACL", "SETUSER", "default", rule);
    assertThat(result.getStdout().trim()).isEqualTo("OK");
  }

  private static void pause() {
    DockerClientFactory.instance().client().pauseContainerCmd(REDIS.getContainerId()).exec();
  }

  private static void unpause() {
    DockerClientFactory.instance().client().unpauseContainerCmd(REDIS.getContainerId()).exec();
  }

  private static boolean paused() {
    return Boolean.TRUE.equals(
        DockerClientFactory.instance()
            .client()
            .inspectContainerCmd(REDIS.getContainerId())
            .exec()
            .getState()
            .getPaused());
  }
}
