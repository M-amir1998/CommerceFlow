package io.github.mamir1998.commerceflow.order.application.saga;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.InventoryCommitted;
import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.InventoryReservationRejected;
import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.InventoryReserved;
import io.github.mamir1998.commerceflow.contracts.events.PaymentMessages.PaymentAuthorized;
import io.github.mamir1998.commerceflow.contracts.events.PaymentMessages.PaymentCaptured;
import io.github.mamir1998.commerceflow.order.application.saga.CheckoutSaga.Compensation;
import io.github.mamir1998.commerceflow.order.application.saga.CheckoutSaga.Decision;
import io.github.mamir1998.commerceflow.order.application.saga.CheckoutSaga.SagaState;
import io.github.mamir1998.commerceflow.order.application.saga.CheckoutSaga.Step;
import io.github.mamir1998.commerceflow.order.domain.OrderState;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/** The saga's decisions for the forward path and stock rejections, without any I/O. */
class CheckoutSagaTest {

  private static final UUID ORDER = UUID.fromString("00000000-0000-0000-0000-00000000000a");
  private static final UUID AUTH = UUID.fromString("00000000-0000-0000-0000-0000000000a1");
  private static final UUID CAPTURE = UUID.fromString("00000000-0000-0000-0000-0000000000c1");
  private static final Supplier<UUID> FIXED_IDS = () -> AUTH;

  private static SagaState in(OrderState state) {
    return new SagaState(
        state,
        Optional.of(AUTH),
        Optional.of(CAPTURE),
        Optional.empty(),
        Set.of(),
        2,
        Optional.empty(),
        Optional.empty());
  }

  private static SagaState fresh() {
    return new SagaState(
        OrderState.RESERVING,
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Set.of(),
        0,
        Optional.empty(),
        Optional.empty());
  }

  @Test
  void forwardPathMovesStepByStepAndEmitsTheNextCommand() {
    Decision reserved =
        CheckoutSaga.onEvent(fresh(), new InventoryReserved(ORDER, UUID.randomUUID()), FIXED_IDS);
    assertThat(reserved.next().orElseThrow().state()).isEqualTo(OrderState.AUTHORIZING);
    assertThat(reserved.next().orElseThrow().authorizationId()).contains(AUTH);
    assertThat(reserved.steps()).containsExactly(Step.AUTHORIZE_PAYMENT);

    Decision authorized =
        CheckoutSaga.onEvent(
            in(OrderState.AUTHORIZING), new PaymentAuthorized(ORDER, AUTH, "ref"), FIXED_IDS);
    assertThat(authorized.next().orElseThrow().state()).isEqualTo(OrderState.COMMITTING_STOCK);
    assertThat(authorized.steps()).containsExactly(Step.COMMIT_INVENTORY);

    Decision committed =
        CheckoutSaga.onEvent(
            in(OrderState.COMMITTING_STOCK), new InventoryCommitted(ORDER), () -> CAPTURE);
    assertThat(committed.next().orElseThrow().state()).isEqualTo(OrderState.CAPTURING);
    assertThat(committed.steps()).containsExactly(Step.CAPTURE_PAYMENT);

    Decision captured =
        CheckoutSaga.onEvent(
            in(OrderState.CAPTURING), new PaymentCaptured(ORDER, CAPTURE, "ref"), FIXED_IDS);
    assertThat(captured.next().orElseThrow().state()).isEqualTo(OrderState.CONFIRMED);
    assertThat(captured.steps()).containsExactly(Step.PUBLISH_ORDER_CONFIRMED);
  }

  @Test
  void transitionsResetTheStepAttemptCounter() {
    Decision d =
        CheckoutSaga.onEvent(
            in(OrderState.AUTHORIZING), new PaymentAuthorized(ORDER, AUTH, "ref"), FIXED_IDS);
    assertThat(d.next().orElseThrow().stepAttempts()).isZero();
  }

  @Test
  void insufficientStockFailsDirectlyBecauseNothingIsHeld() {
    Decision d =
        CheckoutSaga.onEvent(
            fresh(), new InventoryReservationRejected(ORDER, "INSUFFICIENT_STOCK"), FIXED_IDS);
    assertThat(d.next().orElseThrow().state()).isEqualTo(OrderState.FAILED);
    assertThat(d.next().orElseThrow().failureReason()).contains("INSUFFICIENT_STOCK");
    assertThat(d.steps()).containsExactly(Step.PUBLISH_ORDER_FAILED);
  }

  @Test
  void otherRejectionsReleaseFirstBecauseAHoldMightExist() {
    Decision d =
        CheckoutSaga.onEvent(
            fresh(), new InventoryReservationRejected(ORDER, "DEADLINE_PASSED"), FIXED_IDS);
    assertThat(d.next().orElseThrow().state()).isEqualTo(OrderState.COMPENSATING);
    assertThat(d.next().orElseThrow().pending()).containsExactly(Compensation.RELEASE);
    assertThat(d.steps()).containsExactly(Step.RELEASE_INVENTORY);
  }

  @Test
  void staleEventsAreIgnoredNotApplied() {
    // InventoryReserved arriving again after the saga moved on (e.g. a replay).
    assertThat(
            CheckoutSaga.onEvent(
                    in(OrderState.AUTHORIZING),
                    new InventoryReserved(ORDER, UUID.randomUUID()),
                    FIXED_IDS)
                .applied())
        .isFalse();
    // A capture fact arriving before the saga asked for a capture.
    assertThat(
            CheckoutSaga.onEvent(
                    in(OrderState.AUTHORIZING),
                    new PaymentCaptured(ORDER, CAPTURE, "ref"),
                    FIXED_IDS)
                .note())
        .startsWith("STALE_IN_");
  }

  @Test
  void factsAboutAnotherPaymentOperationAreIgnored() {
    Decision d =
        CheckoutSaga.onEvent(
            in(OrderState.AUTHORIZING),
            new PaymentAuthorized(ORDER, UUID.randomUUID(), "ref"),
            FIXED_IDS);
    assertThat(d.applied()).isFalse();
    assertThat(d.note()).isEqualTo("FOREIGN_OPERATION");
  }

  @Test
  void terminalOrdersIgnoreEverything() {
    for (OrderState terminal :
        new OrderState[] {OrderState.CONFIRMED, OrderState.FAILED, OrderState.CANCELLED}) {
      assertThat(
              CheckoutSaga.onEvent(in(terminal), new InventoryCommitted(ORDER), FIXED_IDS).note())
          .isEqualTo("TERMINAL_" + terminal);
    }
  }
}
