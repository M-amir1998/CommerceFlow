package io.github.mamir1998.commerceflow.order.application.saga;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.InventoryCommandRejected;
import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.InventoryCommitted;
import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.InventoryReleased;
import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.InventoryReversed;
import io.github.mamir1998.commerceflow.contracts.events.PaymentMessages.PaymentAuthorized;
import io.github.mamir1998.commerceflow.contracts.events.PaymentMessages.PaymentDeclined;
import io.github.mamir1998.commerceflow.contracts.events.PaymentMessages.PaymentOperationFailed;
import io.github.mamir1998.commerceflow.contracts.events.PaymentMessages.PaymentOutcomeUnknown;
import io.github.mamir1998.commerceflow.contracts.events.PaymentMessages.PaymentVoided;
import io.github.mamir1998.commerceflow.order.application.saga.CheckoutSaga.Compensation;
import io.github.mamir1998.commerceflow.order.application.saga.CheckoutSaga.Decision;
import io.github.mamir1998.commerceflow.order.application.saga.CheckoutSaga.SagaState;
import io.github.mamir1998.commerceflow.order.application.saga.CheckoutSaga.Step;
import io.github.mamir1998.commerceflow.order.domain.OrderState;
import java.util.EnumSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/** Compensation, manual review and deadline decisions of the saga, without I/O. */
class CheckoutSagaCompensationTest {

  private static final UUID ORDER = UUID.fromString("00000000-0000-0000-0000-00000000000b");
  private static final UUID AUTH = UUID.fromString("00000000-0000-0000-0000-0000000000a1");
  private static final UUID CAPTURE = UUID.fromString("00000000-0000-0000-0000-0000000000c1");
  private static final UUID VOID = UUID.fromString("00000000-0000-0000-0000-0000000000d1");
  private static final Supplier<UUID> IDS = () -> VOID;

  private static SagaState in(OrderState state, Set<Compensation> pending) {
    return new SagaState(
        state,
        Optional.of(AUTH),
        Optional.of(CAPTURE),
        pending.contains(Compensation.VOID) ? Optional.of(VOID) : Optional.empty(),
        pending,
        0,
        Optional.of("X"),
        Optional.empty());
  }

  private static SagaState in(OrderState state) {
    return in(state, Set.of());
  }

  private static SagaState after(Decision d) {
    return d.next().orElseThrow();
  }

  @Test
  void declinedPaymentReleasesStockThenFails() {
    Decision declined =
        CheckoutSaga.onEvent(
            in(OrderState.AUTHORIZING),
            new PaymentDeclined(ORDER, AUTH, "INSUFFICIENT_FUNDS"),
            IDS);
    assertThat(after(declined).state()).isEqualTo(OrderState.COMPENSATING);
    assertThat(after(declined).pending()).containsExactly(Compensation.RELEASE);
    assertThat(declined.steps()).containsExactly(Step.RELEASE_INVENTORY);

    Decision released = CheckoutSaga.onEvent(after(declined), new InventoryReleased(ORDER), IDS);
    assertThat(after(released).state()).isEqualTo(OrderState.FAILED);
    assertThat(after(released).failureReason()).contains("PAYMENT_DECLINED");
    assertThat(released.steps()).containsExactly(Step.PUBLISH_ORDER_FAILED);
  }

  @Test
  void rejectedStockCommitVoidsTheAuthorization() {
    Decision d =
        CheckoutSaga.onEvent(
            in(OrderState.COMMITTING_STOCK),
            new InventoryCommandRejected(ORDER, "COMMIT", "EXPIRED"),
            IDS);
    assertThat(after(d).state()).isEqualTo(OrderState.COMPENSATING);
    assertThat(after(d).pending()).containsExactly(Compensation.VOID);
    assertThat(after(d).voidId()).contains(VOID);
    assertThat(d.steps()).containsExactly(Step.VOID_PAYMENT);
    assertThat(after(d).failureReason()).contains("STOCK_COMMIT_EXPIRED");
  }

  /**
   * Capture fails after the stock commit: reverse the stock and void, in any confirmation order.
   */
  @Test
  void failedCaptureReversesStockAndVoidsBeforeFailing() {
    Decision failed =
        CheckoutSaga.onEvent(
            in(OrderState.CAPTURING),
            new PaymentOperationFailed(ORDER, CAPTURE, "CAPTURE", "CAPTURE_REJECTED"),
            IDS);
    assertThat(after(failed).pending())
        .containsExactlyInAnyOrder(Compensation.REVERSE, Compensation.VOID);
    assertThat(failed.steps()).containsExactly(Step.REVERSE_INVENTORY, Step.VOID_PAYMENT);

    Decision voided = CheckoutSaga.onEvent(after(failed), new PaymentVoided(ORDER, VOID), IDS);
    assertThat(after(voided).state())
        .as("still waiting for the reversal")
        .isEqualTo(OrderState.COMPENSATING);
    assertThat(voided.steps()).isEmpty();

    Decision reversed = CheckoutSaga.onEvent(after(voided), new InventoryReversed(ORDER), IDS);
    assertThat(after(reversed).state()).isEqualTo(OrderState.FAILED);
    assertThat(reversed.steps()).containsExactly(Step.PUBLISH_ORDER_FAILED);
  }

  @Test
  void aFailedCompensationGoesToManualReviewNeverToFailed() {
    Decision release =
        CheckoutSaga.onEvent(
            in(OrderState.COMPENSATING, EnumSet.of(Compensation.RELEASE)),
            new InventoryCommandRejected(ORDER, "RELEASE", "NOT_ALLOWED"),
            IDS);
    assertThat(after(release).state()).isEqualTo(OrderState.MANUAL_REVIEW);
    assertThat(release.steps()).containsExactly(Step.PUBLISH_ORDER_NEEDS_REVIEW);

    Decision voidFailed =
        CheckoutSaga.onEvent(
            in(OrderState.COMPENSATING, EnumSet.of(Compensation.VOID)),
            new PaymentOperationFailed(ORDER, VOID, "VOID", "ALREADY_CAPTURED"),
            IDS);
    assertThat(after(voidFailed).state()).isEqualTo(OrderState.MANUAL_REVIEW);
    assertThat(after(voidFailed).reviewNote().orElseThrow()).contains("COMPENSATION_FAILED:VOID");
  }

  @Test
  void unknownPaymentOutcomeGoesToManualReview() {
    Decision d =
        CheckoutSaga.onEvent(
            in(OrderState.AUTHORIZING), new PaymentOutcomeUnknown(ORDER, AUTH, "AUTHORIZE"), IDS);
    assertThat(after(d).state()).isEqualTo(OrderState.MANUAL_REVIEW);
    assertThat(after(d).reviewNote()).contains("PAYMENT_OUTCOME_UNKNOWN:AUTHORIZE");
    assertThat(
            CheckoutSaga.onEvent(
                    in(OrderState.AUTHORIZING),
                    new PaymentOutcomeUnknown(ORDER, UUID.randomUUID(), "AUTHORIZE"),
                    IDS)
                .applied())
        .as("foreign operation")
        .isFalse();
  }

  @Test
  void lateFactsInManualReviewAreRecordedButNeverApplied() {
    Decision d =
        CheckoutSaga.onEvent(
            in(OrderState.MANUAL_REVIEW), new PaymentAuthorized(ORDER, AUTH, "late"), IDS);
    assertThat(after(d).state()).isEqualTo(OrderState.MANUAL_REVIEW);
    assertThat(after(d).reviewNote().orElseThrow())
        .contains("late PaymentAuthorized")
        .contains(AUTH.toString());
    assertThat(d.steps()).isEmpty();
  }

  @Test
  void duplicateOrUnexpectedConfirmationsAreIgnored() {
    SagaState waitingForVoid = in(OrderState.COMPENSATING, EnumSet.of(Compensation.VOID));
    assertThat(CheckoutSaga.onEvent(waitingForVoid, new InventoryReleased(ORDER), IDS).applied())
        .isFalse();
    assertThat(
            CheckoutSaga.onEvent(waitingForVoid, new PaymentVoided(ORDER, UUID.randomUUID()), IDS)
                .note())
        .isEqualTo("FOREIGN_OPERATION");
    assertThat(
            CheckoutSaga.onEvent(in(OrderState.CAPTURING), new InventoryCommitted(ORDER), IDS)
                .applied())
        .isFalse();
  }

  @Test
  void deadlinesResendTheSameStepWithinBudget() {
    Decision d = CheckoutSaga.onDeadline(in(OrderState.AUTHORIZING), 3);
    assertThat(after(d).state()).isEqualTo(OrderState.AUTHORIZING);
    assertThat(after(d).stepAttempts()).isEqualTo(1);
    assertThat(after(d).authorizationId()).as("same operation id").contains(AUTH);
    assertThat(d.steps()).containsExactly(Step.AUTHORIZE_PAYMENT);

    Decision compensating =
        CheckoutSaga.onDeadline(
            in(OrderState.COMPENSATING, EnumSet.of(Compensation.REVERSE, Compensation.VOID)), 3);
    assertThat(compensating.steps()).containsExactly(Step.REVERSE_INVENTORY, Step.VOID_PAYMENT);
  }

  @Test
  void exhaustedBudgetsReleaseAnUnansweredReservationButReviewEverythingLater() {
    SagaState reserving =
        new SagaState(
            OrderState.RESERVING,
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            Set.of(),
            5,
            Optional.empty(),
            Optional.empty());
    Decision release = CheckoutSaga.onDeadline(reserving, 5);
    assertThat(after(release).state()).isEqualTo(OrderState.COMPENSATING);
    assertThat(release.steps()).containsExactly(Step.RELEASE_INVENTORY);

    SagaState capturing = in(OrderState.CAPTURING).withAttempts(10);
    Decision review = CheckoutSaga.onDeadline(capturing, 10);
    assertThat(after(review).state()).isEqualTo(OrderState.MANUAL_REVIEW);
    assertThat(after(review).reviewNote()).contains("STEP_TIMEOUT:CAPTURING");

    assertThat(CheckoutSaga.onDeadline(in(OrderState.CONFIRMED), 3).applied()).isFalse();
    assertThat(CheckoutSaga.onDeadline(in(OrderState.MANUAL_REVIEW), 3).applied()).isFalse();
  }
}
