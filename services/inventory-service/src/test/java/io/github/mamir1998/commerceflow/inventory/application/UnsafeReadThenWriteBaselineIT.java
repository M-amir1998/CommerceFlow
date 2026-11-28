package io.github.mamir1998.commerceflow.inventory.application;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.mamir1998.commerceflow.inventory.application.ReservationResult.Outcome;
import io.github.mamir1998.commerceflow.inventory.domain.ReservationLine;
import io.github.mamir1998.commerceflow.inventory.domain.ReservationRequest;
import io.github.mamir1998.commerceflow.inventory.domain.Sku;
import io.github.mamir1998.commerceflow.inventory.support.PostgresIntegrationTest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * TEACHING BASELINE, TEST CODE ONLY. Shows why the service locks before it checks.
 *
 * <p>The "unsafe" algorithm below reads availability, decides in Java, then writes an absolute
 * value, all inside a READ COMMITTED transaction but without locking the row. A barrier makes every
 * buyer read before any of them writes, which reproduces the race deterministically: all buyers see
 * one free unit, all of them "succeed", and the last write wins. One unit ends up promised to five
 * customers, and no constraint notices, because the stored numbers stay plausible (reserved = 1).
 *
 * <p>This code is deliberately not in {@code src/main}; it can never be wired into the application.
 */
class UnsafeReadThenWriteBaselineIT extends PostgresIntegrationTest {

  private static final Sku LAST_UNIT = Sku.of("LAST-1");
  private static final int BUYERS = 5;

  @Autowired private InventoryService inventory;
  @Autowired private TransactionTemplate tx;

  @BeforeEach
  void setUp() {
    resetDatabase();
    inventory.receive(LAST_UNIT, 1, "the only unit");
  }

  @Test
  void unsafeReadThenWriteOversellsTheLastUnit() throws Exception {
    CyclicBarrier everyoneHasRead = new CyclicBarrier(BUYERS);
    ExecutorService pool = Executors.newFixedThreadPool(BUYERS);
    try {
      List<Future<Boolean>> buyers = new ArrayList<>();
      for (int i = 0; i < BUYERS; i++) {
        buyers.add(pool.submit(() -> unsafeReserveOne(everyoneHasRead)));
      }
      int believedSuccessful = 0;
      for (Future<Boolean> buyer : buyers) {
        if (buyer.get(30, TimeUnit.SECONDS)) {
          believedSuccessful++;
        }
      }

      assertThat(believedSuccessful)
          .as("buyers told 'reserved' for a single unit")
          .isEqualTo(BUYERS);
      assertThat(inventory.getStock(LAST_UNIT).level().reserved())
          .as("the stored counter hides the oversell")
          .isEqualTo(1);
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void theRealServiceGrantsTheLastUnitExactlyOnce() throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(BUYERS);
    try {
      List<Future<ReservationResult>> buyers = new ArrayList<>();
      for (int i = 0; i < BUYERS; i++) {
        buyers.add(
            pool.submit(
                () ->
                    inventory.reserve(
                        ReservationRequest.normalize(
                            UUID.randomUUID(),
                            List.of(new ReservationLine(LAST_UNIT, 1)),
                            clock.instant().plus(Duration.ofMinutes(5))))));
      }
      int granted = 0;
      for (Future<ReservationResult> buyer : buyers) {
        if (buyer.get(30, TimeUnit.SECONDS).outcome() == Outcome.RESERVED) {
          granted++;
        }
      }
      assertThat(granted).isEqualTo(1);
    } finally {
      pool.shutdownNow();
    }
  }

  /** The broken algorithm: read, decide, write an absolute value. Do not copy. */
  private Boolean unsafeReserveOne(CyclicBarrier everyoneHasRead) {
    return tx.execute(
        status -> {
          int[] row =
              jdbc.sql("SELECT on_hand, reserved FROM stock_item WHERE sku = :sku")
                  .param("sku", LAST_UNIT.value())
                  .query((rs, n) -> new int[] {rs.getInt(1), rs.getInt(2)})
                  .single();
          awaitQuietly(everyoneHasRead);
          if (row[0] - row[1] < 1) {
            return false;
          }
          jdbc.sql("UPDATE stock_item SET reserved = :reserved WHERE sku = :sku")
              .param("reserved", row[1] + 1)
              .param("sku", LAST_UNIT.value())
              .update();
          return true;
        });
  }

  private static void awaitQuietly(CyclicBarrier barrier) {
    try {
      barrier.await(10, TimeUnit.SECONDS);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }
}
