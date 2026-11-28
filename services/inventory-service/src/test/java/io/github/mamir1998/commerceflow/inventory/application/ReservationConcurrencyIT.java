package io.github.mamir1998.commerceflow.inventory.application;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.mamir1998.commerceflow.inventory.application.ReservationResult.Outcome;
import io.github.mamir1998.commerceflow.inventory.domain.RejectReason;
import io.github.mamir1998.commerceflow.inventory.domain.ReservationLine;
import io.github.mamir1998.commerceflow.inventory.domain.ReservationRequest;
import io.github.mamir1998.commerceflow.inventory.domain.Sku;
import io.github.mamir1998.commerceflow.inventory.support.InventoryInvariants;
import io.github.mamir1998.commerceflow.inventory.support.PostgresIntegrationTest;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Concurrency behaviour of reservations against real PostgreSQL. Every attempt is classified as
 * granted, business-rejected or technical failure. The tests require zero technical failures, so a
 * timeout or lock error can never pass as "correctly rejected".
 */
class ReservationConcurrencyIT extends PostgresIntegrationTest {

  private static final Sku HOT = Sku.of("HOT-1");
  private static final Sku A = Sku.of("PAIR-A");
  private static final Sku B = Sku.of("PAIR-B");

  @Autowired private InventoryService inventory;
  @Autowired private MeterRegistry meters;

  private double retriesBefore;

  enum Kind {
    GRANTED,
    REJECTED,
    TECHNICAL_FAILURE
  }

  @BeforeEach
  void setUp() {
    resetDatabase();
    retriesBefore = retryCount();
  }

  @AfterEach
  void invariantsHold() {
    InventoryInvariants.assertAll(jdbc);
  }

  /** Many buyers, little stock: exactly the stock is granted, never more. */
  @RepeatedTest(3)
  void concurrentReservationsNeverOversellASingleSku() throws Exception {
    int stock = 10;
    int buyers = 40;
    inventory.receive(HOT, stock, "test stock");

    List<Callable<Kind>> attempts = new ArrayList<>();
    for (int i = 0; i < buyers; i++) {
      attempts.add(() -> classify(reserve(UUID.randomUUID(), List.of(line(HOT, 1)))));
    }
    Map<Kind, Integer> outcomes = runConcurrently(attempts);

    assertThat(outcomes.get(Kind.TECHNICAL_FAILURE)).isZero();
    assertThat(outcomes.get(Kind.GRANTED)).isEqualTo(stock);
    assertThat(outcomes.get(Kind.REJECTED)).isEqualTo(buyers - stock);
    assertThat(inventory.getStock(HOT).level().reserved()).isEqualTo(stock);
    assertThat(inventory.getStock(HOT).level().available()).isZero();
    assertThat(retryCount() - retriesBefore).as("lock-conflict retries").isZero();
  }

  /**
   * Half of the clients list the SKUs as (A, B), the other half as (B, A). Without a global lock
   * order this is the textbook deadlock. The canonical sorted order makes it impossible, and the
   * retry counter staying at zero proves no deadlock was resolved by retrying.
   */
  @RepeatedTest(3)
  void multiSkuReservationsInOppositeOrderDoNotDeadlock() throws Exception {
    int pairs = 20;
    inventory.receive(A, pairs, "test stock");
    inventory.receive(B, pairs, "test stock");

    List<Callable<Kind>> attempts = new ArrayList<>();
    for (int i = 0; i < pairs; i++) {
      List<ReservationLine> lines =
          i % 2 == 0 ? List.of(line(A, 1), line(B, 1)) : List.of(line(B, 1), line(A, 1));
      attempts.add(() -> classify(reserve(UUID.randomUUID(), lines)));
    }
    Map<Kind, Integer> outcomes = runConcurrently(attempts);

    assertThat(outcomes.get(Kind.TECHNICAL_FAILURE)).isZero();
    assertThat(outcomes.get(Kind.GRANTED)).isEqualTo(pairs);
    assertThat(inventory.getStock(A).level().reserved()).isEqualTo(pairs);
    assertThat(inventory.getStock(B).level().reserved()).isEqualTo(pairs);
    assertThat(retryCount() - retriesBefore).as("deadlock retries").isZero();
  }

  /** The same command delivered many times at once (e.g. redelivery) reserves stock once. */
  @RepeatedTest(3)
  void duplicateConcurrentCommandsForOneOrderReserveOnce() throws Exception {
    inventory.receive(HOT, 100, "test stock");
    UUID orderId = UUID.randomUUID();
    List<ReservationLine> lines = List.of(line(HOT, 3));

    List<Callable<ReservationResult>> attempts = new ArrayList<>();
    for (int i = 0; i < 8; i++) {
      attempts.add(() -> reserve(orderId, lines));
    }
    List<ReservationResult> results = runAll(attempts);

    assertThat(results).allMatch(r -> r.outcome() == Outcome.RESERVED);
    assertThat(results).filteredOn(r -> !r.replayed()).hasSize(1);
    assertThat(results)
        .extracting(r -> r.reservation().id())
        .containsOnly(results.get(0).reservation().id());
    assertThat(inventory.getStock(HOT).level().reserved()).isEqualTo(3);
    assertThat(
            jdbc.sql("SELECT count(*) FROM reservation WHERE order_id = :id")
                .param("id", orderId)
                .query(Long.class)
                .single())
        .isEqualTo(1);
  }

  // ---- helpers -----------------------------------------------------------------------------

  private ReservationResult reserve(UUID orderId, List<ReservationLine> lines) {
    return inventory.reserve(
        ReservationRequest.normalize(orderId, lines, clock.instant().plus(Duration.ofMinutes(15))));
  }

  private static ReservationLine line(Sku sku, int quantity) {
    return new ReservationLine(sku, quantity);
  }

  private static Kind classify(ReservationResult result) {
    if (result.outcome() == Outcome.RESERVED) {
      return Kind.GRANTED;
    }
    if (result.outcome() == Outcome.REJECTED
        && result.reservation().rejectReason().orElseThrow() == RejectReason.INSUFFICIENT_STOCK) {
      return Kind.REJECTED;
    }
    return Kind.TECHNICAL_FAILURE;
  }

  private double retryCount() {
    return meters.find(TransientRetry.RETRY_METRIC).counters().stream()
        .mapToDouble(c -> c.count())
        .sum();
  }

  private static Map<Kind, Integer> runConcurrently(List<Callable<Kind>> tasks) throws Exception {
    Map<Kind, Integer> counts = new EnumMap<>(Kind.class);
    for (Kind k : Kind.values()) {
      counts.put(k, 0);
    }
    List<Callable<Kind>> guarded = new ArrayList<>();
    for (Callable<Kind> task : tasks) {
      guarded.add(
          () -> {
            try {
              return task.call();
            } catch (Exception e) {
              return Kind.TECHNICAL_FAILURE;
            }
          });
    }
    for (Kind k : runAll(guarded)) {
      counts.merge(k, 1, Integer::sum);
    }
    return counts;
  }

  /** Starts all tasks at the same instant (latch) on a pool as large as the task list. */
  private static <T> List<T> runAll(List<Callable<T>> tasks) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
    CountDownLatch start = new CountDownLatch(1);
    try {
      List<Future<T>> futures = new ArrayList<>();
      for (Callable<T> task : tasks) {
        futures.add(
            pool.submit(
                () -> {
                  start.await();
                  return task.call();
                }));
      }
      start.countDown();
      List<T> results = new ArrayList<>();
      for (Future<T> future : futures) {
        results.add(future.get(60, TimeUnit.SECONDS));
      }
      return results;
    } finally {
      pool.shutdownNow();
    }
  }
}
