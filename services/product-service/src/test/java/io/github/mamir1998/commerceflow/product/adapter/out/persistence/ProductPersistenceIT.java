package io.github.mamir1998.commerceflow.product.adapter.out.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.mamir1998.commerceflow.product.PostgresIntegrationTest;
import io.github.mamir1998.commerceflow.product.application.DuplicateSkuException;
import io.github.mamir1998.commerceflow.product.application.PageResult;
import io.github.mamir1998.commerceflow.product.application.ProductCatalogService;
import io.github.mamir1998.commerceflow.product.application.ProductCommands.CreateProduct;
import io.github.mamir1998.commerceflow.product.application.ProductSearch;
import io.github.mamir1998.commerceflow.product.application.ProductStore;
import io.github.mamir1998.commerceflow.product.application.StaleVersionException;
import io.github.mamir1998.commerceflow.product.domain.Product;
import io.github.mamir1998.commerceflow.product.domain.ProductStatus;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/** Schema, constraints and concurrency behaviour against real PostgreSQL. */
class ProductPersistenceIT extends PostgresIntegrationTest {

  @Autowired private ProductCatalogService catalog;
  @Autowired private ProductStore store;
  @Autowired private JdbcClient jdbc;
  @Autowired private TransactionTemplate tx;

  @BeforeEach
  void cleanTable() {
    jdbc.sql("DELETE FROM product").update();
  }

  @Test
  void flywayAppliedAllMigrationsAndHibernateValidatedTheMapping() {
    List<String> versions =
        jdbc.sql("SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank")
            .query(String.class)
            .list();
    assertThat(versions).containsExactly("1", "2");
  }

  @Test
  void databaseConstraintsRejectInvalidRowsEvenWhenJavaIsBypassed() {
    assertThatThrownBy(() -> rawInsert("MUG-01", 0, "EUR", "ACTIVE"))
        .isInstanceOf(DataIntegrityViolationException.class)
        .hasMessageContaining("ck_product_price_positive");
    assertThatThrownBy(() -> rawInsert("mug-01", 100, "EUR", "ACTIVE"))
        .hasMessageContaining("ck_product_sku_format");
    assertThatThrownBy(() -> rawInsert("MUG-01", 100, "eur", "ACTIVE"))
        .hasMessageContaining("ck_product_currency_format");
    assertThatThrownBy(() -> rawInsert("MUG-01", 100, "EUR", "DELETED"))
        .hasMessageContaining("ck_product_status");
  }

  /**
   * Many threads create the same SKU at the same moment. Several of them can pass the service's
   * "does it exist?" pre-check, so only the unique constraint can guarantee a single winner.
   */
  @RepeatedTest(3)
  void concurrentCreatesOfOneSkuProduceExactlyOneProduct() throws Exception {
    int threads = 8;
    CountDownLatch start = new CountDownLatch(1);
    List<Callable<Boolean>> attempts = new ArrayList<>();
    for (int i = 0; i < threads; i++) {
      attempts.add(
          () -> {
            start.await();
            try {
              catalog.create(new CreateProduct("RACE-1", "Contended", 500, "EUR"));
              return true;
            } catch (DuplicateSkuException expected) {
              return false;
            }
          });
    }

    List<Boolean> outcomes = runConcurrently(attempts, start);

    assertThat(outcomes).containsOnlyOnce(true);
    assertThat(
            jdbc.sql("SELECT count(*) FROM product WHERE sku = 'RACE-1'")
                .query(Long.class)
                .single())
        .isEqualTo(1);
  }

  /**
   * Two transactions read version 0, then both try to write. PostgreSQL serializes the two UPDATEs
   * on the row lock; the second re-checks {@code WHERE version = 0}, matches no row, and Hibernate
   * reports an optimistic-lock failure. Exactly one write survives: no lost update.
   */
  @RepeatedTest(3)
  void concurrentUpdatesFromTheSameVersionLetExactlyOneWin() throws Exception {
    UUID id = catalog.create(new CreateProduct("LOCK-1", "Original", 1000, "EUR")).id();
    CyclicBarrier bothHaveRead = new CyclicBarrier(2);
    CountDownLatch start = new CountDownLatch(1);

    List<Callable<Boolean>> writers = new ArrayList<>();
    for (String name : List.of("Writer A", "Writer B")) {
      writers.add(
          () -> {
            start.await();
            try {
              tx.executeWithoutResult(
                  status -> {
                    Product product = store.findById(id).orElseThrow();
                    await(bothHaveRead);
                    product.rename(name, Instant.now());
                    store.update(product, 0);
                  });
              return true;
            } catch (StaleVersionException expected) {
              return false;
            }
          });
    }

    List<Boolean> outcomes = runConcurrently(writers, start);

    assertThat(outcomes).containsExactlyInAnyOrder(true, false);
    Product stored = catalog.get(id);
    assertThat(stored.version()).isEqualTo(1);
    assertThat(stored.name()).isIn("Writer A", "Writer B");
  }

  @Test
  void searchFiltersSortsAndPagesWithoutOverlap() {
    for (int i = 1; i <= 25; i++) {
      catalog.create(
          new CreateProduct(String.format("ITEM-%03d", i), "Item " + i, i * 100L, "EUR"));
    }
    Product inactive = catalog.getBySku("ITEM-025");
    catalog.deactivate(inactive.id(), inactive.version());

    PageResult<Product> cheapActive =
        store.search(search(ProductStatus.ACTIVE, null, null, 1000L, "price,desc", 0, 5));
    assertThat(cheapActive.totalItems()).isEqualTo(10);
    assertThat(cheapActive.items())
        .extracting(p -> p.price().minorUnits())
        .containsExactly(1000L, 900L, 800L, 700L, 600L);

    Set<UUID> seen = new HashSet<>();
    long total = 0;
    for (int page = 0; page < 3; page++) {
      PageResult<Product> result =
          store.search(search(ProductStatus.ACTIVE, null, null, null, "sku", page, 10));
      total = result.totalItems();
      result.items().forEach(p -> assertThat(seen.add(p.id())).isTrue());
    }
    assertThat(total).isEqualTo(24);
    assertThat(seen).hasSize(24);

    assertThat(store.search(search(null, "ITEM-02", null, null, "sku", 0, 10)).items())
        .extracting(p -> p.sku().value())
        .containsExactly("ITEM-020", "ITEM-021", "ITEM-022", "ITEM-023", "ITEM-024", "ITEM-025");
  }

  @Test
  void timestampsRoundTripExactly() {
    Product created = catalog.create(new CreateProduct("TIME-1", "Clock", 100, "EUR"));
    assertThat(catalog.get(created.id()).createdAt()).isEqualTo(created.createdAt());
  }

  private ProductSearch search(
      ProductStatus status, String prefix, Long min, Long max, String sort, int page, int size) {
    return ProductSearch.fromRequest(
        status,
        prefix,
        min,
        max,
        sort,
        page,
        size,
        new io.github.mamir1998.commerceflow.product.application.CatalogProperties(
            "EUR", 20, 100, 1000));
  }

  private void rawInsert(String sku, long price, String currency, String status) {
    jdbc.sql(
            """
            INSERT INTO product (id, sku, name, price_minor, currency, status, version,
                                 created_at, updated_at)
            VALUES (:id, :sku, 'Raw', :price, :currency, :status, 0, now(), now())
            """)
        .param("id", UUID.randomUUID())
        .param("sku", sku)
        .param("price", price)
        .param("currency", currency)
        .param("status", status)
        .update();
  }

  private static <T> List<T> runConcurrently(List<Callable<T>> tasks, CountDownLatch start)
      throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
    try {
      List<Future<T>> futures = new ArrayList<>();
      for (Callable<T> task : tasks) {
        futures.add(pool.submit(task));
      }
      start.countDown();
      List<T> results = new ArrayList<>();
      for (Future<T> future : futures) {
        results.add(future.get(30, TimeUnit.SECONDS));
      }
      return results;
    } finally {
      pool.shutdownNow();
    }
  }

  private static void await(CyclicBarrier barrier) {
    try {
      barrier.await(10, TimeUnit.SECONDS);
    } catch (Exception e) {
      throw new IllegalStateException("Barrier failed", e);
    }
  }
}
