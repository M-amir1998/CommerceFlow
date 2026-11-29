package io.github.mamir1998.commerceflow.inventory.application;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.mamir1998.commerceflow.inventory.application.ReservationResult.Outcome;
import io.github.mamir1998.commerceflow.inventory.domain.ReservationLine;
import io.github.mamir1998.commerceflow.inventory.domain.ReservationRequest;
import io.github.mamir1998.commerceflow.inventory.domain.ReservationState;
import io.github.mamir1998.commerceflow.inventory.domain.Sku;
import io.github.mamir1998.commerceflow.inventory.support.InventoryInvariants;
import io.github.mamir1998.commerceflow.inventory.support.PostgresIntegrationTest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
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
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** Commit, release, reverse and expiry, including races, against real PostgreSQL. */
class ReservationLifecycleIT extends PostgresIntegrationTest {

  private static final Sku CHAIR = Sku.of("CHAIR-1");
  private static final Sku TABLE = Sku.of("TABLE-1");
  private static final Duration TTL = Duration.ofMinutes(15);

  @Autowired private InventoryService inventory;

  @BeforeEach
  void setUp() {
    resetDatabase();
    inventory.receive(CHAIR, 50, "initial");
    inventory.receive(TABLE, 50, "initial");
  }

  @AfterEach
  void invariantsHold() {
    InventoryInvariants.assertAll(jdbc);
  }

  private UUID reserved(int chairs, int tables) {
    UUID orderId = UUID.randomUUID();
    ReservationResult result =
        inventory.reserve(
            ReservationRequest.normalize(
                orderId,
                List.of(new ReservationLine(CHAIR, chairs), new ReservationLine(TABLE, tables)),
                clock.instant().plus(TTL)));
    assertThat(result.outcome()).isEqualTo(Outcome.RESERVED);
    return orderId;
  }

  private int onHand(Sku sku) {
    return inventory.getStock(sku).level().onHand();
  }

  private int reserved(Sku sku) {
    return inventory.getStock(sku).level().reserved();
  }

  private long movements(UUID orderId, String kind) {
    return jdbc.sql("SELECT count(*) FROM stock_movement WHERE order_id = :id AND kind = :kind")
        .param("id", orderId)
        .param("kind", kind)
        .query(Long.class)
        .single();
  }

  @Test
  void commitTakesUnitsOutOfStockAndARepeatIsANoOp() {
    UUID orderId = reserved(2, 1);

    ReservationResult first = inventory.commit(orderId);
    // A retry after a lost reply (crash between commit and response) gets the same answer.
    ReservationResult retry = inventory.commit(orderId);

    assertThat(first.outcome()).isEqualTo(Outcome.COMMITTED);
    assertThat(first.replayed()).isFalse();
    assertThat(retry.outcome()).isEqualTo(Outcome.COMMITTED);
    assertThat(retry.replayed()).isTrue();
    assertThat(onHand(CHAIR)).isEqualTo(48);
    assertThat(reserved(CHAIR)).isZero();
    assertThat(onHand(TABLE)).isEqualTo(49);
    assertThat(movements(orderId, "COMMIT")).isEqualTo(2);
  }

  @Test
  void releaseReturnsHeldUnitsOnceAndCommitAfterReleaseIsRefused() {
    UUID orderId = reserved(3, 1);

    assertThat(inventory.release(orderId).outcome()).isEqualTo(Outcome.RELEASED);
    assertThat(inventory.release(orderId).replayed()).isTrue();
    assertThat(inventory.commit(orderId).outcome()).isEqualTo(Outcome.NOT_ALLOWED);

    assertThat(reserved(CHAIR)).isZero();
    assertThat(onHand(CHAIR)).isEqualTo(50);
    assertThat(movements(orderId, "RELEASE")).isEqualTo(2);
  }

  @Test
  void committedStockCannotBeReleasedButCanBeReversedExactlyOnce() {
    UUID orderId = reserved(4, 2);
    inventory.commit(orderId);

    assertThat(inventory.release(orderId).outcome()).isEqualTo(Outcome.NOT_ALLOWED);
    ReservationResult reversed = inventory.reverse(orderId);
    ReservationResult again = inventory.reverse(orderId);

    assertThat(reversed.outcome()).isEqualTo(Outcome.REVERSED);
    assertThat(again.replayed()).isTrue();
    assertThat(onHand(CHAIR)).isEqualTo(50);
    assertThat(onHand(TABLE)).isEqualTo(50);
    assertThat(movements(orderId, "REVERSE")).isEqualTo(2);
  }

  @Test
  void reverseIsRefusedForStockThatWasNeverCommitted() {
    UUID orderId = reserved(1, 1);
    assertThat(inventory.reverse(orderId).outcome()).isEqualTo(Outcome.NOT_ALLOWED);
    assertThat(inventory.reverse(UUID.randomUUID()).outcome()).isEqualTo(Outcome.NOT_FOUND);
  }

  /** The deadline is decided by the clock, not by whether the worker has run yet. */
  @Test
  void aCommitAfterTheDeadlineExpiresTheReservationInsteadOfTakingStock() {
    UUID orderId = reserved(5, 1);
    clock.advance(TTL);

    ReservationResult late = inventory.commit(orderId);
    ReservationResult retry = inventory.commit(orderId);

    assertThat(late.outcome()).isEqualTo(Outcome.EXPIRED);
    assertThat(late.replayed()).isFalse();
    assertThat(retry.outcome()).isEqualTo(Outcome.EXPIRED);
    assertThat(retry.replayed()).isTrue();
    assertThat(onHand(CHAIR)).isEqualTo(50);
    assertThat(reserved(CHAIR)).isZero();
    assertThat(movements(orderId, "COMMIT")).isZero();
  }

  @Test
  void expiryWorkerReturnsOnlyOverdueReservations() {
    UUID early = reserved(1, 1);
    clock.advance(Duration.ofMinutes(10));
    UUID later = reserved(2, 2);
    clock.advance(Duration.ofMinutes(6)); // early is 16 min old (overdue), later is 6 min old

    assertThat(inventory.expireOverdue()).isEqualTo(1);
    assertThat(inventory.expireOverdue()).isZero();

    assertThat(inventory.findReservation(early).orElseThrow().state())
        .isEqualTo(ReservationState.EXPIRED);
    assertThat(inventory.findReservation(later).orElseThrow().state())
        .isEqualTo(ReservationState.RESERVED);
    assertThat(reserved(CHAIR)).isEqualTo(2);
  }

  /** Out-of-order delivery: the release arrives before the reserve it compensates. */
  @Test
  void releaseBeforeReserveLeavesATombstoneSoTheLateReserveHoldsNothing() {
    UUID orderId = UUID.randomUUID();

    ReservationResult tombstone = inventory.release(orderId);
    ReservationResult lateReserve =
        inventory.reserve(
            ReservationRequest.normalize(
                orderId, List.of(new ReservationLine(CHAIR, 5)), clock.instant().plus(TTL)));

    assertThat(tombstone.outcome()).isEqualTo(Outcome.RELEASED);
    assertThat(tombstone.reservation().isTombstone()).isTrue();
    assertThat(lateReserve.outcome()).isEqualTo(Outcome.RELEASED);
    assertThat(lateReserve.replayed()).isTrue();
    assertThat(reserved(CHAIR)).isZero();
  }

  /**
   * Commits race the expiry worker (two instances) for reservations that are all past their
   * deadline. Each reservation must end EXPIRED exactly once: one EXPIRE movement per line, no
   * COMMIT movement, stock fully returned.
   */
  @RepeatedTest(3)
  void commitsRacingTwoExpiryWorkersExpireEachReservationExactlyOnce() throws Exception {
    List<UUID> orders = new ArrayList<>();
    for (int i = 0; i < 6; i++) {
      orders.add(reserved(1, 1));
    }
    clock.advance(TTL.plusSeconds(1));

    List<Callable<Object>> tasks = new ArrayList<>();
    tasks.add(() -> inventory.expireOverdue());
    tasks.add(() -> inventory.expireOverdue());
    for (UUID orderId : orders) {
      tasks.add(() -> inventory.commit(orderId));
    }
    runConcurrently(tasks);

    for (UUID orderId : orders) {
      assertThat(inventory.findReservation(orderId).orElseThrow().state())
          .isEqualTo(ReservationState.EXPIRED);
      assertThat(movements(orderId, "EXPIRE")).isEqualTo(2);
      assertThat(movements(orderId, "COMMIT")).isZero();
    }
    assertThat(reserved(CHAIR)).isZero();
    assertThat(onHand(CHAIR)).isEqualTo(50);
  }

  /** Commit and release race for the same order: exactly one wins; stock moves exactly once. */
  @RepeatedTest(3)
  void commitAndReleaseRacingForTheSameOrderApplyExactlyOne() throws Exception {
    List<UUID> orders = new ArrayList<>();
    for (int i = 0; i < 5; i++) {
      orders.add(reserved(1, 1));
    }

    List<Callable<Object>> tasks = new ArrayList<>();
    for (UUID orderId : orders) {
      tasks.add(() -> inventory.commit(orderId));
      tasks.add(() -> inventory.release(orderId));
    }
    runConcurrently(tasks);

    int committed = 0;
    for (UUID orderId : orders) {
      ReservationState state = inventory.findReservation(orderId).orElseThrow().state();
      assertThat(state).isIn(ReservationState.COMMITTED, ReservationState.RELEASED);
      long commits = movements(orderId, "COMMIT");
      long releases = movements(orderId, "RELEASE");
      assertThat(commits + releases).as("exactly one transition applied").isEqualTo(2);
      assertThat(commits == 0 || releases == 0).as("never both committed and released").isTrue();
      if (state == ReservationState.COMMITTED) {
        committed++;
      }
    }
    assertThat(reserved(CHAIR)).isZero();
    assertThat(onHand(CHAIR)).isEqualTo(50 - committed);
  }

  private static void runConcurrently(List<Callable<Object>> tasks) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
    CountDownLatch start = new CountDownLatch(1);
    try {
      List<Future<Object>> futures = new ArrayList<>();
      for (Callable<Object> task : tasks) {
        futures.add(
            pool.submit(
                () -> {
                  start.await();
                  return task.call();
                }));
      }
      start.countDown();
      for (Future<Object> future : futures) {
        future.get(60, TimeUnit.SECONDS); // rethrows any technical failure
      }
    } finally {
      pool.shutdownNow();
    }
  }
}
