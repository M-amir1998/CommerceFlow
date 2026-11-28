package io.github.mamir1998.commerceflow.inventory.domain;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Snapshot of a stored reservation.
 *
 * @param lines the requested lines (also kept for REJECTED, for audit); empty only for a release
 *     tombstone
 * @param expiresAt deadline after which a RESERVED hold is returned; empty only for a tombstone
 */
public record Reservation(
    UUID id,
    UUID orderId,
    ReservationState state,
    Optional<RejectReason> rejectReason,
    List<ReservationLine> lines,
    Optional<Instant> expiresAt,
    long version,
    Instant createdAt,
    Instant updatedAt) {

  public Reservation {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(orderId, "orderId");
    Objects.requireNonNull(state, "state");
    Objects.requireNonNull(rejectReason, "rejectReason");
    Objects.requireNonNull(expiresAt, "expiresAt");
    lines = List.copyOf(lines);
  }

  /**
   * A release that arrived before any reserve for the order. It holds nothing, but its existence
   * makes a late-arriving reserve a no-op instead of a stock leak.
   */
  public boolean isTombstone() {
    return state == ReservationState.RELEASED && lines.isEmpty();
  }

  public boolean deadlinePassed(Instant now) {
    return expiresAt.map(deadline -> !now.isBefore(deadline)).orElse(false);
  }
}
