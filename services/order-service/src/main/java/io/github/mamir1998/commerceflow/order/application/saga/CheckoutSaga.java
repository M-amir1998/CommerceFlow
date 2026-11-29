package io.github.mamir1998.commerceflow.order.application.saga;

import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.InventoryCommitted;
import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.InventoryReservationRejected;
import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.InventoryReserved;
import io.github.mamir1998.commerceflow.contracts.events.PaymentMessages.PaymentAuthorized;
import io.github.mamir1998.commerceflow.contracts.events.PaymentMessages.PaymentCaptured;
import io.github.mamir1998.commerceflow.order.domain.OrderState;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * The checkout saga as a pure decision function: given the saga's current state and an incoming
 * fact, return the next state and the steps (commands to send, facts to publish), or "ignore" with
 * a reason. No I/O here, so every transition is unit-testable.
 *
 * <p>Order of effects: reserve stock, authorize payment, commit stock, capture payment, confirm.
 * Authorizing before committing stock means a declined card never touches committed stock;
 * capturing last means money is taken only once the goods are definitely allocated.
 *
 * <p>Every event is checked against (1) the order state table, so nothing moves backwards or out of
 * a terminal state, and (2) the expected operation id, so a fact about an older or foreign payment
 * operation cannot advance this saga. Anything that does not fit is ignored and counted; it is
 * never thrown (which would retry and dead-letter a harmless late event).
 */
public final class CheckoutSaga {

  private CheckoutSaga() {}

  /** What the handler must emit, in this order, inside the saga's transaction. */
  public enum Step {
    RESERVE_INVENTORY,
    AUTHORIZE_PAYMENT,
    COMMIT_INVENTORY,
    CAPTURE_PAYMENT,
    RELEASE_INVENTORY,
    REVERSE_INVENTORY,
    VOID_PAYMENT,
    PUBLISH_ORDER_CONFIRMED,
    PUBLISH_ORDER_FAILED,
    PUBLISH_ORDER_NEEDS_REVIEW
  }

  /** Compensations still outstanding while the saga is COMPENSATING. */
  public enum Compensation {
    RELEASE,
    REVERSE,
    VOID
  }

  /** The saga-relevant part of an order. */
  public record SagaState(
      OrderState state,
      Optional<UUID> authorizationId,
      Optional<UUID> captureId,
      Optional<UUID> voidId,
      Set<Compensation> pending,
      int stepAttempts,
      Optional<String> failureReason,
      Optional<String> reviewNote) {

    public SagaState {
      Objects.requireNonNull(state, "state");
      Objects.requireNonNull(authorizationId, "authorizationId");
      Objects.requireNonNull(captureId, "captureId");
      Objects.requireNonNull(voidId, "voidId");
      pending = pending.isEmpty() ? Set.of() : Set.copyOf(EnumSet.copyOf(pending));
      Objects.requireNonNull(failureReason, "failureReason");
      Objects.requireNonNull(reviewNote, "reviewNote");
    }

    SagaState moveTo(OrderState next) {
      if (!state.canTransitionTo(next)) {
        throw new IllegalStateException("Saga bug: " + state + " -> " + next + " not allowed");
      }
      return new SagaState(
          next, authorizationId, captureId, voidId, pending, 0, failureReason, reviewNote);
    }

    SagaState withAuthorization(UUID id) {
      return new SagaState(
          state,
          Optional.of(id),
          captureId,
          voidId,
          pending,
          stepAttempts,
          failureReason,
          reviewNote);
    }

    SagaState withCapture(UUID id) {
      return new SagaState(
          state,
          authorizationId,
          Optional.of(id),
          voidId,
          pending,
          stepAttempts,
          failureReason,
          reviewNote);
    }

    SagaState withVoid(UUID id) {
      return new SagaState(
          state,
          authorizationId,
          captureId,
          Optional.of(id),
          pending,
          stepAttempts,
          failureReason,
          reviewNote);
    }

    SagaState withPending(Set<Compensation> next) {
      return new SagaState(
          state, authorizationId, captureId, voidId, next, stepAttempts, failureReason, reviewNote);
    }

    SagaState failedBecause(String reason) {
      return new SagaState(
          state,
          authorizationId,
          captureId,
          voidId,
          pending,
          stepAttempts,
          Optional.of(reason),
          reviewNote);
    }

    SagaState noted(String note) {
      return new SagaState(
          state,
          authorizationId,
          captureId,
          voidId,
          pending,
          stepAttempts,
          failureReason,
          Optional.of(note));
    }
  }

  /**
   * @param next the new state, or empty if the event was ignored
   * @param steps what to emit (empty when ignored)
   * @param note why it was ignored, or a short description of the transition
   */
  public record Decision(Optional<SagaState> next, List<Step> steps, String note) {

    static Decision ignore(String why) {
      return new Decision(Optional.empty(), List.of(), why);
    }

    static Decision to(SagaState next, String note, Step... steps) {
      return new Decision(Optional.of(next), List.of(steps), note);
    }

    public boolean applied() {
      return next.isPresent();
    }
  }

  /** Reservation rejections that guarantee nothing is held, so the order can fail directly. */
  static final Set<String> NOTHING_HELD_REASONS = Set.of("INSUFFICIENT_STOCK", "UNKNOWN_SKU");

  public static Decision onEvent(SagaState s, Record event, Supplier<UUID> ids) {
    if (s.state().isTerminal()) {
      return Decision.ignore("TERMINAL_" + s.state());
    }
    return switch (event) {
      case InventoryReserved e ->
          whenIn(
              s,
              OrderState.RESERVING,
              () ->
                  Decision.to(
                      s.moveTo(OrderState.AUTHORIZING).withAuthorization(ids.get()),
                      "stock reserved",
                      Step.AUTHORIZE_PAYMENT));
      case InventoryReservationRejected e ->
          whenIn(s, OrderState.RESERVING, () -> rejected(s, e.reason()));
      case PaymentAuthorized e ->
          whenOperation(
              s,
              OrderState.AUTHORIZING,
              s.authorizationId(),
              e.operationId(),
              () ->
                  Decision.to(
                      s.moveTo(OrderState.COMMITTING_STOCK),
                      "payment authorized",
                      Step.COMMIT_INVENTORY));
      case InventoryCommitted e ->
          whenIn(
              s,
              OrderState.COMMITTING_STOCK,
              () ->
                  Decision.to(
                      s.moveTo(OrderState.CAPTURING).withCapture(ids.get()),
                      "stock committed",
                      Step.CAPTURE_PAYMENT));
      case PaymentCaptured e ->
          whenOperation(
              s,
              OrderState.CAPTURING,
              s.captureId(),
              e.operationId(),
              () ->
                  Decision.to(
                      s.moveTo(OrderState.CONFIRMED),
                      "payment captured",
                      Step.PUBLISH_ORDER_CONFIRMED));
      default -> Decision.ignore("UNHANDLED_" + event.getClass().getSimpleName());
    };
  }

  private static Decision rejected(SagaState s, String reason) {
    if (NOTHING_HELD_REASONS.contains(reason)) {
      return Decision.to(
          s.moveTo(OrderState.FAILED).failedBecause(reason),
          "reservation rejected",
          Step.PUBLISH_ORDER_FAILED);
    }
    // Any other reason (e.g. DEADLINE_PASSED on a re-sent reserve) does not prove that nothing is
    // held, so release first; releasing is always safe (a tombstone if nothing exists).
    return Decision.to(
        s.moveTo(OrderState.COMPENSATING)
            .failedBecause(reason)
            .withPending(Set.of(Compensation.RELEASE)),
        "reservation rejected, releasing",
        Step.RELEASE_INVENTORY);
  }

  private static Decision whenIn(SagaState s, OrderState expected, Supplier<Decision> transition) {
    return s.state() == expected ? transition.get() : Decision.ignore("STALE_IN_" + s.state());
  }

  private static Decision whenOperation(
      SagaState s,
      OrderState expected,
      Optional<UUID> expectedOp,
      UUID actualOp,
      Supplier<Decision> transition) {
    if (s.state() != expected) {
      return Decision.ignore("STALE_IN_" + s.state());
    }
    if (expectedOp.isEmpty() || !expectedOp.get().equals(actualOp)) {
      return Decision.ignore("FOREIGN_OPERATION");
    }
    return transition.get();
  }
}
