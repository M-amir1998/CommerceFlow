package io.github.mamir1998.commerceflow.order.application.saga;

import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.InventoryCommandRejected;
import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.InventoryCommitted;
import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.InventoryReleased;
import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.InventoryReservationRejected;
import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.InventoryReserved;
import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.InventoryReversed;
import io.github.mamir1998.commerceflow.contracts.events.PaymentMessages.PaymentAuthorized;
import io.github.mamir1998.commerceflow.contracts.events.PaymentMessages.PaymentCaptured;
import io.github.mamir1998.commerceflow.contracts.events.PaymentMessages.PaymentDeclined;
import io.github.mamir1998.commerceflow.contracts.events.PaymentMessages.PaymentOperationFailed;
import io.github.mamir1998.commerceflow.contracts.events.PaymentMessages.PaymentOutcomeUnknown;
import io.github.mamir1998.commerceflow.contracts.events.PaymentMessages.PaymentVoided;
import io.github.mamir1998.commerceflow.order.domain.OrderState;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * The checkout saga as a pure decision function: given the saga's current state and an incoming
 * fact (or an expired deadline), return the next state and the steps to emit, or "ignore" with a
 * reason. No I/O here, so every transition is unit-testable.
 *
 * <h2>Order of effects</h2>
 *
 * Reserve stock, authorize payment, commit stock, capture payment, confirm. A declined payment
 * never touches committed stock; money is captured only once the goods are definitely allocated.
 *
 * <h2>Compensation</h2>
 *
 * <table>
 *   <caption>Compensation by failed step</caption>
 *   <tr><th>Failure</th><th>Outstanding compensations</th></tr>
 *   <tr><td>payment declined / authorization failed</td><td>RELEASE (stock hold)</td></tr>
 *   <tr><td>stock commit rejected (e.g. reservation expired)</td><td>VOID (authorization)</td></tr>
 *   <tr><td>capture failed after stock commit</td><td>REVERSE (committed stock) + VOID</td></tr>
 *   <tr><td>unanswered reservation after the step budget</td><td>RELEASE</td></tr>
 * </table>
 *
 * FAILED is reached only when every compensation is confirmed. A compensation that fails, an
 * unknown payment outcome or an exhausted budget after authorization lead to MANUAL_REVIEW: never
 * to a "resolved" state that is not proven.
 *
 * <p>Every fact is checked against (1) the order state table and (2) the expected operation id.
 * Anything that does not fit is ignored and counted; it is never thrown (which would retry and
 * dead-letter a harmless late event).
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

    SagaState withAttempts(int attempts) {
      return new SagaState(
          state, authorizationId, captureId, voidId, pending, attempts, failureReason, reviewNote);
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
    if (s.state() == OrderState.MANUAL_REVIEW) {
      // An operator resolves the order. Late facts (e.g. a payment that settled after all) are
      // recorded for them, never applied automatically.
      return Decision.to(
          s.noted(
              "late "
                  + event.getClass().getSimpleName()
                  + operationOf(event).map(id -> " " + id).orElse("")),
          "late fact recorded for manual review");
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
          whenIn(s, OrderState.RESERVING, () -> rejected(s, e.reason(), ids));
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

      // ---- forward steps that fail: start compensation ----
      case PaymentDeclined e ->
          whenOperation(
              s,
              OrderState.AUTHORIZING,
              s.authorizationId(),
              e.operationId(),
              () -> compensate(s, "PAYMENT_DECLINED", EnumSet.of(Compensation.RELEASE), ids));
      case PaymentOperationFailed e -> paymentFailed(s, e, ids);
      case InventoryCommandRejected e -> inventoryRejected(s, e, ids);
      case PaymentOutcomeUnknown e ->
          isOwnOperation(s, e.operationId())
              ? review(s, "PAYMENT_OUTCOME_UNKNOWN:" + e.operation())
              : Decision.ignore("FOREIGN_OPERATION");

      // ---- compensation confirmations ----
      case InventoryReleased e -> compensated(s, Compensation.RELEASE);
      case InventoryReversed e -> compensated(s, Compensation.REVERSE);
      case PaymentVoided e ->
          whenOperation(
              s,
              OrderState.COMPENSATING,
              s.voidId(),
              e.operationId(),
              () -> compensated(s, Compensation.VOID));
      default -> Decision.ignore("UNHANDLED_" + event.getClass().getSimpleName());
    };
  }

  private static Decision rejected(SagaState s, String reason, Supplier<UUID> ids) {
    if (NOTHING_HELD_REASONS.contains(reason)) {
      return Decision.to(
          s.moveTo(OrderState.FAILED).failedBecause(reason),
          "reservation rejected",
          Step.PUBLISH_ORDER_FAILED);
    }
    // Any other reason (e.g. DEADLINE_PASSED on a re-sent reserve) does not prove that nothing is
    // held, so release first; releasing is always safe (a tombstone if nothing exists).
    return compensate(s, reason, EnumSet.of(Compensation.RELEASE), ids);
  }

  private static Decision paymentFailed(SagaState s, PaymentOperationFailed e, Supplier<UUID> ids) {
    return switch (e.operation()) {
      // Definite failure: nothing was authorized, only the stock hold must go.
      case "AUTHORIZE" ->
          whenOperation(
              s,
              OrderState.AUTHORIZING,
              s.authorizationId(),
              e.operationId(),
              () ->
                  compensate(
                      s, "PAYMENT_FAILED:" + e.reason(), EnumSet.of(Compensation.RELEASE), ids));
      // Stock is already committed and no money was taken: put the stock back exactly once and
      // release the authorization.
      case "CAPTURE" ->
          whenOperation(
              s,
              OrderState.CAPTURING,
              s.captureId(),
              e.operationId(),
              () ->
                  compensate(
                      s,
                      "CAPTURE_FAILED:" + e.reason(),
                      EnumSet.of(Compensation.REVERSE, Compensation.VOID),
                      ids));
      case "VOID" ->
          whenOperation(
              s,
              OrderState.COMPENSATING,
              s.voidId(),
              e.operationId(),
              () -> review(s, "COMPENSATION_FAILED:VOID:" + e.reason()));
      default -> Decision.ignore("UNHANDLED_OPERATION_" + e.operation());
    };
  }

  private static Decision inventoryRejected(
      SagaState s, InventoryCommandRejected e, Supplier<UUID> ids) {
    if ("COMMIT".equals(e.command())) {
      // Commit refused (typically EXPIRED: inventory already returned the stock), so only the
      // authorization must be voided; no money was taken.
      return whenIn(
          s,
          OrderState.COMMITTING_STOCK,
          () -> compensate(s, "STOCK_COMMIT_" + e.reason(), EnumSet.of(Compensation.VOID), ids));
    }
    Compensation c = "RELEASE".equals(e.command()) ? Compensation.RELEASE : Compensation.REVERSE;
    if (s.state() == OrderState.COMPENSATING && s.pending().contains(c)) {
      return review(s, "COMPENSATION_FAILED:" + e.command() + ":" + e.reason());
    }
    return Decision.ignore("STALE_IN_" + s.state());
  }

  /** Enters COMPENSATING with the given outstanding compensations and emits their commands. */
  private static Decision compensate(
      SagaState s, String reason, Set<Compensation> todo, Supplier<UUID> ids) {
    SagaState next = s.moveTo(OrderState.COMPENSATING).failedBecause(reason).withPending(todo);
    if (todo.contains(Compensation.VOID)) {
      next = next.withVoid(ids.get());
    }
    return Decision.to(next, "compensating: " + reason, stepsFor(todo));
  }

  /** One compensation confirmed; FAILED once nothing is outstanding. */
  private static Decision compensated(SagaState s, Compensation done) {
    if (s.state() != OrderState.COMPENSATING || !s.pending().contains(done)) {
      return Decision.ignore("STALE_IN_" + s.state());
    }
    EnumSet<Compensation> rest = EnumSet.noneOf(Compensation.class);
    rest.addAll(s.pending());
    rest.remove(done);
    if (rest.isEmpty()) {
      return Decision.to(
          s.withPending(Set.of()).moveTo(OrderState.FAILED),
          "compensation complete",
          Step.PUBLISH_ORDER_FAILED);
    }
    return Decision.to(s.withPending(rest), done + " confirmed");
  }

  private static Decision review(SagaState s, String why) {
    return Decision.to(
        s.moveTo(OrderState.MANUAL_REVIEW).noted(why),
        "manual review: " + why,
        Step.PUBLISH_ORDER_NEEDS_REVIEW);
  }

  // ---- deadlines ----------------------------------------------------------------------------

  /**
   * Decides what to do when the current step is overdue: re-send its commands with the same
   * operation ids while the budget lasts; afterwards release stock if nothing beyond a reservation
   * can exist (RESERVING), otherwise hand the order to an operator.
   */
  public static Decision onDeadline(SagaState s, int budget) {
    if (currentSteps(s).isEmpty()) {
      return Decision.ignore("NOT_WAITING_IN_" + s.state());
    }
    if (s.stepAttempts() < budget) {
      return Decision.to(
          s.withAttempts(s.stepAttempts() + 1),
          "re-send after deadline",
          currentSteps(s).toArray(Step[]::new));
    }
    if (s.state() == OrderState.RESERVING) {
      return compensate(
          s,
          "RESERVATION_TIMEOUT",
          EnumSet.of(Compensation.RELEASE),
          () -> {
            throw new IllegalStateException("release needs no new operation id");
          });
    }
    return review(s, "STEP_TIMEOUT:" + s.state());
  }

  /** The commands of the step the saga is waiting for; re-sent unchanged by retries. */
  public static List<Step> currentSteps(SagaState s) {
    return switch (s.state()) {
      case RESERVING -> List.of(Step.RESERVE_INVENTORY);
      case AUTHORIZING -> List.of(Step.AUTHORIZE_PAYMENT);
      case COMMITTING_STOCK -> List.of(Step.COMMIT_INVENTORY);
      case CAPTURING -> List.of(Step.CAPTURE_PAYMENT);
      case COMPENSATING -> List.of(stepsFor(s.pending()));
      default -> List.of();
    };
  }

  /** Compensation commands in a fixed order: stock first, then payment. */
  private static Step[] stepsFor(Set<Compensation> compensations) {
    List<Step> steps = new ArrayList<>();
    if (compensations.contains(Compensation.REVERSE)) {
      steps.add(Step.REVERSE_INVENTORY);
    }
    if (compensations.contains(Compensation.RELEASE)) {
      steps.add(Step.RELEASE_INVENTORY);
    }
    if (compensations.contains(Compensation.VOID)) {
      steps.add(Step.VOID_PAYMENT);
    }
    return steps.toArray(Step[]::new);
  }

  private static boolean isOwnOperation(SagaState s, UUID operationId) {
    return s.authorizationId().filter(operationId::equals).isPresent()
        || s.captureId().filter(operationId::equals).isPresent()
        || s.voidId().filter(operationId::equals).isPresent();
  }

  private static Optional<UUID> operationOf(Record event) {
    return switch (event) {
      case PaymentAuthorized e -> Optional.of(e.operationId());
      case PaymentCaptured e -> Optional.of(e.operationId());
      case PaymentDeclined e -> Optional.of(e.operationId());
      case PaymentVoided e -> Optional.of(e.operationId());
      case PaymentOperationFailed e -> Optional.of(e.operationId());
      case PaymentOutcomeUnknown e -> Optional.of(e.operationId());
      default -> Optional.empty();
    };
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
