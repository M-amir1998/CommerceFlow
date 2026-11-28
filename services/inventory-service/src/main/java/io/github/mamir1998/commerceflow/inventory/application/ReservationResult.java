package io.github.mamir1998.commerceflow.inventory.application;

import io.github.mamir1998.commerceflow.inventory.domain.Reservation;
import io.github.mamir1998.commerceflow.inventory.domain.ReservationState;
import java.util.Objects;

/**
 * Business result of a reservation command. Expected outcomes (rejection, conflict, refusal) are
 * values, not exceptions, so a message consumer can map them to reply events without try/catch.
 *
 * @param outcome what happened
 * @param reservation the reservation after the command (null only for {@link Outcome#NOT_FOUND})
 * @param replayed true if the command had been applied before and nothing changed now: the caller
 *     gets the same answer as the first time (idempotent retry)
 */
public record ReservationResult(Outcome outcome, Reservation reservation, boolean replayed) {

  public enum Outcome {
    RESERVED,
    REJECTED,
    COMMITTED,
    RELEASED,
    EXPIRED,
    REVERSED,
    /** The order already has a reservation with different lines. */
    CONFLICT,
    /** The transition is not allowed from the current state (e.g. release after commit). */
    NOT_ALLOWED,
    /** No reservation exists for the order. */
    NOT_FOUND
  }

  public ReservationResult {
    Objects.requireNonNull(outcome, "outcome");
    if (reservation == null && outcome != Outcome.NOT_FOUND) {
      throw new IllegalArgumentException("reservation is required for outcome " + outcome);
    }
  }

  public static ReservationResult notFound() {
    return new ReservationResult(Outcome.NOT_FOUND, null, false);
  }

  /** The outcome that reports a reservation's current state. */
  public static Outcome outcomeOf(ReservationState state) {
    return switch (state) {
      case RESERVED -> Outcome.RESERVED;
      case REJECTED -> Outcome.REJECTED;
      case COMMITTED -> Outcome.COMMITTED;
      case RELEASED -> Outcome.RELEASED;
      case EXPIRED -> Outcome.EXPIRED;
      case REVERSED -> Outcome.REVERSED;
    };
  }
}
