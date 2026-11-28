package io.github.mamir1998.commerceflow.inventory.application;

import io.github.mamir1998.commerceflow.inventory.domain.MovementKind;
import io.github.mamir1998.commerceflow.inventory.domain.RejectReason;
import io.github.mamir1998.commerceflow.inventory.domain.Reservation;
import io.github.mamir1998.commerceflow.inventory.domain.ReservationLine;
import io.github.mamir1998.commerceflow.inventory.domain.ReservationState;
import io.github.mamir1998.commerceflow.inventory.domain.Sku;
import io.github.mamir1998.commerceflow.inventory.domain.StockItem;
import io.github.mamir1998.commerceflow.inventory.domain.StockLevel;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Port for inventory persistence. Every method must run inside a transaction opened by {@link
 * InventoryService}. Lock order, which all callers follow to avoid deadlocks: first the reservation
 * row, then stock rows in ascending SKU order.
 */
public interface InventoryRepository {

  /**
   * Inserts a RESERVED reservation unless one already exists for the order ({@code INSERT ... ON
   * CONFLICT DO NOTHING}). A concurrent insert for the same order waits for the other transaction
   * and then sees its row. The current transaction is never aborted by the duplicate.
   *
   * @return true if this call inserted the row (which this transaction then holds locked)
   */
  boolean insertReservationIfAbsent(UUID id, UUID orderId, Instant expiresAt, Instant now);

  /**
   * Inserts a release tombstone unless a reservation already exists for the order.
   *
   * @return true if this call inserted it
   */
  boolean insertTombstoneIfAbsent(UUID id, UUID orderId, Instant now);

  /** Loads a reservation and its lines, locking the reservation row ({@code FOR UPDATE}). */
  Optional<Reservation> lockReservation(UUID orderId);

  /**
   * Locks the stock rows of the given SKUs ({@code FOR UPDATE}) in ascending SKU order. SKUs
   * without a stock row are absent from the result.
   */
  Map<Sku, StockLevel> lockStock(List<Sku> skus);

  /**
   * Applies a change to one locked stock row. The SQL repeats the CHECK constraint conditions; a
   * violation means a bug and throws.
   */
  void changeStock(Sku sku, int onHandDelta, int reservedDelta, Instant now);

  void insertLines(UUID reservationId, List<ReservationLine> lines);

  void updateState(
      UUID reservationId, ReservationState state, Optional<RejectReason> reason, Instant now);

  void recordMovement(
      Sku sku,
      MovementKind kind,
      int onHandDelta,
      int reservedDelta,
      Optional<UUID> orderId,
      Optional<String> reason,
      Instant now);

  Optional<Reservation> findReservation(UUID orderId);

  Optional<StockItem> findStock(Sku sku);

  /** Adds received units, creating the stock row if needed; empty if the upper bound is hit. */
  Optional<StockItem> receive(Sku sku, int quantity, Instant now);

  /**
   * Changes on-hand by {@code delta} if the result keeps {@code reserved <= onHand <= bound}.
   *
   * @return the new stock, or empty if the row is missing or the change would break the bounds
   */
  Optional<StockItem> adjust(Sku sku, int delta, Instant now);

  /** Order ids of RESERVED reservations whose deadline has passed, oldest deadline first. */
  List<UUID> findOverdueReservations(Instant now, int limit);

  /**
   * Locks one overdue RESERVED reservation with {@code FOR UPDATE SKIP LOCKED}. If another
   * transaction (a commit, or another worker) holds it, it is skipped instead of waited for.
   */
  Optional<Reservation> lockOverdueReservation(UUID orderId, Instant now);
}
