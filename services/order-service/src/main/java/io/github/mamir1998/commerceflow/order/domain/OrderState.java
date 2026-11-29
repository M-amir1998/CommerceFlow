package io.github.mamir1998.commerceflow.order.domain;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * Order states and the transitions between them. The checkout saga (milestone 8) drives these; the
 * table here is the single authority on which moves are legal, so a late or duplicated event can
 * never push an order backwards or out of a terminal state.
 *
 * <pre>
 * PENDING → RESERVING → AUTHORIZING → COMMITTING_STOCK → CAPTURING → CONFIRMED
 *              │   │         │                │               │
 *              │   └──► FAILED (nothing held)  │               │
 *              └──────────────┴──► COMPENSATING ◄──────────────┘
 *                                     │   (void / release / reverse / refund)
 *                                     ├──► FAILED          (all side effects undone)
 *                                     └──► MANUAL_REVIEW   (an outcome could not be confirmed)
 * </pre>
 *
 * Order of effects: reserve stock, authorize payment, commit stock, capture, confirm (ADR to follow
 * with the saga). CONFIRMED implies a captured payment and committed stock. FAILED implies every
 * side effect was undone; unresolved compensation stays COMPENSATING or MANUAL_REVIEW and is never
 * reported as a finished failure.
 */
public enum OrderState {
  PENDING,
  RESERVING,
  AUTHORIZING,
  COMMITTING_STOCK,
  CAPTURING,
  CONFIRMED,
  COMPENSATING,
  FAILED,
  CANCELLED,
  MANUAL_REVIEW;

  private static final Map<OrderState, Set<OrderState>> ALLOWED =
      Map.of(
          PENDING, EnumSet.of(RESERVING, CANCELLED),
          // COMPENSATING from RESERVING: a reservation may exist although no positive answer
          // arrived (timeout, ambiguous rejection), so stock is released before FAILED.
          RESERVING, EnumSet.of(AUTHORIZING, FAILED, COMPENSATING, MANUAL_REVIEW),
          AUTHORIZING, EnumSet.of(COMMITTING_STOCK, COMPENSATING, MANUAL_REVIEW),
          COMMITTING_STOCK, EnumSet.of(CAPTURING, COMPENSATING, MANUAL_REVIEW),
          CAPTURING, EnumSet.of(CONFIRMED, COMPENSATING, MANUAL_REVIEW),
          COMPENSATING, EnumSet.of(FAILED, MANUAL_REVIEW),
          MANUAL_REVIEW, EnumSet.of(COMPENSATING, CONFIRMED, FAILED),
          CONFIRMED, EnumSet.noneOf(OrderState.class),
          FAILED, EnumSet.noneOf(OrderState.class),
          CANCELLED, EnumSet.noneOf(OrderState.class));

  public boolean canTransitionTo(OrderState target) {
    return ALLOWED.get(this).contains(target);
  }

  /** No further transition is possible. MANUAL_REVIEW is not terminal: an operator resolves it. */
  public boolean isTerminal() {
    return ALLOWED.get(this).isEmpty();
  }
}
