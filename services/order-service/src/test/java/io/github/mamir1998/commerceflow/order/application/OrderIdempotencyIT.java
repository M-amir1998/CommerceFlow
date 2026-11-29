package io.github.mamir1998.commerceflow.order.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.mamir1998.commerceflow.order.application.CatalogPort.CatalogUnavailableException;
import io.github.mamir1998.commerceflow.order.application.OrderExceptions.IdempotencyConflictException;
import io.github.mamir1998.commerceflow.order.application.OrderExceptions.ProductsUnavailableException;
import io.github.mamir1998.commerceflow.order.application.OrderService.PlaceOrderResult;
import io.github.mamir1998.commerceflow.order.domain.IdempotencyKey;
import io.github.mamir1998.commerceflow.order.domain.OrderRequest;
import io.github.mamir1998.commerceflow.order.domain.OrderState;
import io.github.mamir1998.commerceflow.order.domain.Sku;
import io.github.mamir1998.commerceflow.order.support.PostgresIntegrationTest;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** Idempotent order creation against real PostgreSQL, including concurrent identical requests. */
class OrderIdempotencyIT extends PostgresIntegrationTest {

  private static final Requester ALICE = new Requester("alice-sub", false);
  private static final Requester BOB = new Requester("bob-sub", false);

  @Autowired private OrderService orders;

  @BeforeEach
  void setUp() {
    resetDatabase();
    catalog.put("MUG-1", 1299, true);
    catalog.put("LAMP-1", 3999, true);
    catalog.put("OLD-1", 500, false);
  }

  private static OrderRequest request(String sku, int qty) {
    return OrderRequest.normalize(List.of(new OrderRequest.Item(Sku.of(sku), qty)));
  }

  private long count(String table) {
    return jdbc.sql("SELECT count(*) FROM " + table).query(Long.class).single();
  }

  @Test
  void placesAPendingOrderWithServerComputedTotalAndOneOutboxMessage() {
    PlaceOrderResult result =
        orders.place(
            ALICE,
            new IdempotencyKey("key-0000001"),
            OrderRequest.normalize(
                List.of(
                    new OrderRequest.Item(Sku.of("MUG-1"), 2),
                    new OrderRequest.Item(Sku.of("LAMP-1"), 1))));

    assertThat(result.replayed()).isFalse();
    assertThat(result.order().state()).isEqualTo(OrderState.RESERVING);
    assertThat(result.order().total().minorUnits()).isEqualTo(2 * 1299 + 3999);
    assertThat(count("outbox_message")).as("OrderPlaced + ReserveInventory").isEqualTo(2);
    String payload =
        jdbc.sql(
                "SELECT payload::text FROM outbox_message WHERE aggregate_id = :id AND message_type = 'OrderPlaced'")
            .param("id", result.order().id())
            .query(String.class)
            .single();
    assertThat(payload).contains("\"totalMinor\": 6597").doesNotContain("alice-sub");
  }

  /**
   * Ten copies of the same request with the same key arrive at the same moment (a client retrying
   * aggressively after timeouts). Exactly one order, one idempotency record and one outbox message
   * must exist, and every caller receives that same order.
   */
  @RepeatedTest(3)
  void concurrentIdenticalRequestsCreateExactlyOneOrder() throws Exception {
    IdempotencyKey key = new IdempotencyKey("retry-" + UUID.randomUUID());
    int clients = 10;
    ExecutorService pool = Executors.newFixedThreadPool(clients);
    CountDownLatch start = new CountDownLatch(1);
    try {
      List<Future<PlaceOrderResult>> futures = new ArrayList<>();
      for (int i = 0; i < clients; i++) {
        futures.add(
            pool.submit(
                () -> {
                  start.await();
                  return orders.place(ALICE, key, request("MUG-1", 1));
                }));
      }
      start.countDown();
      List<PlaceOrderResult> results = new ArrayList<>();
      for (Future<PlaceOrderResult> f : futures) {
        results.add(f.get(60, TimeUnit.SECONDS));
      }

      assertThat(results).extracting(r -> r.order().id()).containsOnly(results.get(0).order().id());
      assertThat(results).filteredOn(r -> !r.replayed()).hasSize(1);
      assertThat(count("customer_order")).isEqualTo(1);
      assertThat(count("idempotency_record")).isEqualTo(1);
      assertThat(count("outbox_message")).as("OrderPlaced + ReserveInventory").isEqualTo(2);
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void sameKeyWithADifferentRequestIsAConflict() {
    IdempotencyKey key = new IdempotencyKey("key-0000002");
    orders.place(ALICE, key, request("MUG-1", 1));

    assertThatThrownBy(() -> orders.place(ALICE, key, request("MUG-1", 2)))
        .isInstanceOf(IdempotencyConflictException.class);
    assertThat(count("customer_order")).isEqualTo(1);
  }

  @Test
  void replayDoesNotCallTheCatalogAgainAndKeepsTheOriginalPrice() {
    IdempotencyKey key = new IdempotencyKey("key-0000003");
    PlaceOrderResult first = orders.place(ALICE, key, request("MUG-1", 1));
    catalog.put("MUG-1", 9999, true); // price change after the order was placed
    int callsBefore = catalog.calls();

    PlaceOrderResult replay = orders.place(ALICE, key, request("mug-1", 1));

    assertThat(replay.replayed()).isTrue();
    assertThat(replay.order().total().minorUnits()).isEqualTo(1299);
    assertThat(catalog.calls()).isEqualTo(callsBefore);
    assertThat(replay.order().id()).isEqualTo(first.order().id());
  }

  @Test
  void keysAreScopedPerCustomer() {
    IdempotencyKey key = new IdempotencyKey("shared-key-01");
    UUID a = orders.place(ALICE, key, request("MUG-1", 1)).order().id();
    UUID b = orders.place(BOB, key, request("MUG-1", 1)).order().id();

    assertThat(a).isNotEqualTo(b);
    assertThat(count("customer_order")).isEqualTo(2);
  }

  @Test
  void unknownOrInactiveProductsRejectTheOrderWithoutClaimingTheKey() {
    IdempotencyKey key = new IdempotencyKey("key-0000004");
    assertThatThrownBy(() -> orders.place(ALICE, key, request("OLD-1", 1)))
        .isInstanceOf(ProductsUnavailableException.class)
        .extracting(e -> ((ProductsUnavailableException) e).skus())
        .isEqualTo(List.of("OLD-1"));
    assertThatThrownBy(() -> orders.place(ALICE, key, request("NOPE-1", 1)))
        .isInstanceOf(ProductsUnavailableException.class);
    assertThat(count("customer_order")).isZero();
    assertThat(count("idempotency_record")).isZero();
  }

  @Test
  void catalogOutageCreatesNothingSoTheSameKeyWorksLater() {
    IdempotencyKey key = new IdempotencyKey("key-0000005");
    catalog.setDown(true);
    assertThatThrownBy(() -> orders.place(ALICE, key, request("MUG-1", 1)))
        .isInstanceOf(CatalogUnavailableException.class);
    assertThat(count("idempotency_record")).isZero();

    catalog.setDown(false);
    assertThat(orders.place(ALICE, key, request("MUG-1", 1)).replayed()).isFalse();
  }
}
