package io.github.mamir1998.commerceflow.inventory.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.mamir1998.commerceflow.inventory.application.InventoryExceptions.InvalidDeadlineException;
import io.github.mamir1998.commerceflow.inventory.application.InventoryExceptions.StockAdjustmentRejectedException;
import io.github.mamir1998.commerceflow.inventory.application.InventoryExceptions.StockItemNotFoundException;
import io.github.mamir1998.commerceflow.inventory.application.ReservationResult.Outcome;
import io.github.mamir1998.commerceflow.inventory.domain.RejectReason;
import io.github.mamir1998.commerceflow.inventory.domain.ReservationLine;
import io.github.mamir1998.commerceflow.inventory.domain.ReservationRequest;
import io.github.mamir1998.commerceflow.inventory.domain.ReservationState;
import io.github.mamir1998.commerceflow.inventory.domain.Sku;
import io.github.mamir1998.commerceflow.inventory.support.InventoryInvariants;
import io.github.mamir1998.commerceflow.inventory.support.PostgresIntegrationTest;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;

/** Single-threaded reservation and stock rules against real PostgreSQL. */
class ReservationRulesIT extends PostgresIntegrationTest {

  private static final Sku MUG = Sku.of("MUG-1");
  private static final Sku LAMP = Sku.of("LAMP-1");

  @Autowired private InventoryService inventory;

  @BeforeEach
  void setUp() {
    resetDatabase();
    inventory.receive(MUG, 5, "initial");
    inventory.receive(LAMP, 1, "initial");
  }

  @AfterEach
  void invariantsHold() {
    InventoryInvariants.assertAll(jdbc);
  }

  private ReservationResult reserve(UUID orderId, ReservationLine... lines) {
    return inventory.reserve(
        ReservationRequest.normalize(
            orderId, List.of(lines), clock.instant().plus(Duration.ofMinutes(10))));
  }

  @Test
  void reservationIsAllOrNothingAcrossLines() {
    ReservationResult result =
        reserve(UUID.randomUUID(), new ReservationLine(MUG, 2), new ReservationLine(LAMP, 2));

    assertThat(result.outcome()).isEqualTo(Outcome.REJECTED);
    assertThat(result.reservation().rejectReason()).contains(RejectReason.INSUFFICIENT_STOCK);
    // The satisfiable MUG line must not have been held either.
    assertThat(inventory.getStock(MUG).level().reserved()).isZero();
    assertThat(inventory.getStock(LAMP).level().reserved()).isZero();
  }

  @Test
  void unknownSkuIsRejectedAndHoldsNothing() {
    ReservationResult result =
        reserve(
            UUID.randomUUID(),
            new ReservationLine(MUG, 1),
            new ReservationLine(Sku.of("NOPE-1"), 1));

    assertThat(result.outcome()).isEqualTo(Outcome.REJECTED);
    assertThat(result.reservation().rejectReason()).contains(RejectReason.UNKNOWN_SKU);
    assertThat(inventory.getStock(MUG).level().reserved()).isZero();
  }

  @Test
  void rejectionIsDurableSoARetryGetsTheSameAnswerEvenAfterRestock() {
    UUID orderId = UUID.randomUUID();
    assertThat(reserve(orderId, new ReservationLine(LAMP, 3)).outcome())
        .isEqualTo(Outcome.REJECTED);

    inventory.receive(LAMP, 10, "restock");
    ReservationResult retry = reserve(orderId, new ReservationLine(LAMP, 3));

    assertThat(retry.outcome()).isEqualTo(Outcome.REJECTED);
    assertThat(retry.replayed()).isTrue();
    assertThat(inventory.getStock(LAMP).level().reserved()).isZero();
  }

  @Test
  void sameOrderWithDifferentLinesIsAConflictAndChangesNothing() {
    UUID orderId = UUID.randomUUID();
    reserve(orderId, new ReservationLine(MUG, 1));

    ReservationResult conflict = reserve(orderId, new ReservationLine(MUG, 2));

    assertThat(conflict.outcome()).isEqualTo(Outcome.CONFLICT);
    assertThat(inventory.getStock(MUG).level().reserved()).isEqualTo(1);
  }

  @Test
  void duplicateSkusInARequestAreMergedBeforeChecking() {
    ReservationResult result =
        reserve(UUID.randomUUID(), new ReservationLine(MUG, 2), new ReservationLine(MUG, 3));

    assertThat(result.outcome()).isEqualTo(Outcome.RESERVED);
    assertThat(result.reservation().lines()).containsExactly(new ReservationLine(MUG, 5));
    assertThat(inventory.getStock(MUG).level().available()).isZero();
  }

  @Test
  void deadlinesMustBeInTheFutureAndWithinTheMaximumTtl() {
    UUID orderId = UUID.randomUUID();
    List<ReservationLine> lines = List.of(new ReservationLine(MUG, 1));

    assertThatThrownBy(
            () -> inventory.reserve(ReservationRequest.normalize(orderId, lines, clock.instant())))
        .isInstanceOf(InvalidDeadlineException.class);
    assertThatThrownBy(
            () ->
                inventory.reserve(
                    ReservationRequest.normalize(
                        orderId, lines, clock.instant().plus(Duration.ofHours(2)))))
        .isInstanceOf(InvalidDeadlineException.class);
    assertThat(inventory.findReservation(orderId)).isEmpty();
  }

  @Test
  void adjustmentCannotReduceOnHandBelowReserved() {
    reserve(UUID.randomUUID(), new ReservationLine(MUG, 4));

    assertThatThrownBy(() -> inventory.adjust(MUG, -2, "count"))
        .isInstanceOf(StockAdjustmentRejectedException.class);
    assertThat(inventory.adjust(MUG, -1, "count").level().onHand()).isEqualTo(4);
    assertThatThrownBy(() -> inventory.adjust(Sku.of("NOPE-1"), 1, "count"))
        .isInstanceOf(StockItemNotFoundException.class);
  }

  @Test
  void receiptsAreBoundedSoTheIntegerColumnCannotOverflow() {
    assertThatThrownBy(
            () -> {
              for (int i = 0; i < 1001; i++) {
                inventory.receive(MUG, 1_000_000, "bulk");
              }
            })
        .isInstanceOf(StockAdjustmentRejectedException.class);
    assertThat(inventory.getStock(MUG).level().onHand()).isLessThanOrEqualTo(1_000_000_000);
  }

  @Test
  void databaseConstraintsRejectImpossibleStockEvenIfJavaIsBypassed() {
    assertThatThrownBy(
            () ->
                jdbc.sql("UPDATE stock_item SET reserved = on_hand + 1 WHERE sku = 'MUG-1'")
                    .update())
        .isInstanceOf(DataIntegrityViolationException.class)
        .hasMessageContaining("ck_stock_item_reserved_within_on_hand");
    assertThatThrownBy(
            () ->
                jdbc.sql("UPDATE stock_item SET on_hand = -1, reserved = 0 WHERE sku = 'MUG-1'")
                    .update())
        .hasMessageContaining("ck_stock_item_on_hand_non_negative");
  }

  @Test
  void reservedStateIsStoredWithLinesAndDeadline() {
    UUID orderId = UUID.randomUUID();
    reserve(orderId, new ReservationLine(LAMP, 1), new ReservationLine(MUG, 2));

    var stored = inventory.findReservation(orderId).orElseThrow();
    assertThat(stored.state()).isEqualTo(ReservationState.RESERVED);
    assertThat(stored.lines())
        .containsExactly(new ReservationLine(LAMP, 1), new ReservationLine(MUG, 2));
    assertThat(stored.expiresAt()).contains(START.plus(Duration.ofMinutes(10)));
  }
}
