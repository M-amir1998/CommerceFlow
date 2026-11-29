package io.github.mamir1998.commerceflow.contracts.events;

import static io.github.mamir1998.commerceflow.contracts.events.Require.nonEmpty;
import static io.github.mamir1998.commerceflow.contracts.events.Require.positive;
import static io.github.mamir1998.commerceflow.contracts.events.Require.present;
import static io.github.mamir1998.commerceflow.contracts.events.Require.text;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Inventory commands ({@link Topics#INVENTORY_COMMANDS}) and facts ({@link
 * Topics#INVENTORY_EVENTS}), schema version 1. Every command is idempotent per order id, so the
 * inventory service answers a redelivered command with the same fact.
 */
public final class InventoryMessages {

  private InventoryMessages() {}

  public record Line(String sku, int quantity) {
    public Line {
      text(sku, "sku");
      positive(quantity, "quantity");
    }
  }

  // ---- commands ----

  /** Hold stock for an order until {@code expiresAt}, all lines or none. */
  public record ReserveInventory(UUID orderId, List<Line> lines, Instant expiresAt) {
    public ReserveInventory {
      present(orderId, "orderId");
      lines = nonEmpty(lines, "lines");
      present(expiresAt, "expiresAt");
    }
  }

  /** Take the reserved units out of stock (order is being confirmed). */
  public record CommitInventory(UUID orderId) {
    public CommitInventory {
      present(orderId, "orderId");
    }
  }

  /** Give held units back (compensation before commit). */
  public record ReleaseInventory(UUID orderId) {
    public ReleaseInventory {
      present(orderId, "orderId");
    }
  }

  /** Undo a commit (compensation after commit), exactly once. */
  public record ReverseInventory(UUID orderId) {
    public ReverseInventory {
      present(orderId, "orderId");
    }
  }

  // ---- facts ----

  public record InventoryReserved(UUID orderId, UUID reservationId) {
    public InventoryReserved {
      present(orderId, "orderId");
      present(reservationId, "reservationId");
    }
  }

  /**
   * @param reason {@code INSUFFICIENT_STOCK} or {@code UNKNOWN_SKU}; consumers must tolerate new
   *     values
   */
  public record InventoryReservationRejected(UUID orderId, String reason) {
    public InventoryReservationRejected {
      present(orderId, "orderId");
      text(reason, "reason");
    }
  }

  public record InventoryCommitted(UUID orderId) {
    public InventoryCommitted {
      present(orderId, "orderId");
    }
  }

  public record InventoryReleased(UUID orderId) {
    public InventoryReleased {
      present(orderId, "orderId");
    }
  }

  public record InventoryReversed(UUID orderId) {
    public InventoryReversed {
      present(orderId, "orderId");
    }
  }

  /**
   * A commit, release or reverse that could not be applied. This is a business outcome, not a
   * transient failure: retrying the same command yields the same answer.
   *
   * @param command {@code COMMIT}, {@code RELEASE} or {@code REVERSE}
   * @param reason {@code EXPIRED} (deadline passed, stock returned), {@code NOT_ALLOWED} or {@code
   *     NOT_FOUND}
   */
  public record InventoryCommandRejected(UUID orderId, String command, String reason) {
    public InventoryCommandRejected {
      present(orderId, "orderId");
      text(command, "command");
      text(reason, "reason");
    }
  }
}
