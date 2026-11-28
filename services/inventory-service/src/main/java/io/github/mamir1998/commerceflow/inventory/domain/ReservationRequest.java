package io.github.mamir1998.commerceflow.inventory.domain;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;

/**
 * A request to hold stock for one order, in canonical form: duplicate SKUs merged, lines sorted by
 * SKU. The sort order matters. Every transaction that touches several stock rows locks them in this
 * same order, which prevents two reservations from deadlocking each other (A waits for B while B
 * waits for A).
 *
 * @param orderId the business key; at most one reservation exists per order
 * @param lines canonical lines (sorted, unique SKUs, immutable)
 * @param expiresAt when unconfirmed stock is returned to the pool
 */
public record ReservationRequest(UUID orderId, List<ReservationLine> lines, Instant expiresAt) {

  public static final int MAX_LINES = 50;

  public ReservationRequest {
    Objects.requireNonNull(orderId, "orderId");
    Objects.requireNonNull(expiresAt, "expiresAt");
    lines = List.copyOf(lines);
    if (lines.isEmpty() || lines.size() > MAX_LINES) {
      throw new DomainValidationException(
          "A reservation needs 1 to " + MAX_LINES + " distinct SKUs");
    }
    for (int i = 1; i < lines.size(); i++) {
      if (lines.get(i - 1).sku().value().compareTo(lines.get(i).sku().value()) >= 0) {
        throw new IllegalArgumentException("Lines must be sorted by SKU without duplicates");
      }
    }
  }

  /** Builds the canonical form from arbitrary client lines (merging repeated SKUs). */
  public static ReservationRequest normalize(
      UUID orderId, List<ReservationLine> rawLines, Instant expiresAt) {
    Map<String, Integer> merged = new TreeMap<>();
    Map<String, Sku> skus = new TreeMap<>();
    for (ReservationLine line : rawLines) {
      merged.merge(line.sku().value(), line.quantity(), Math::addExact);
      skus.put(line.sku().value(), line.sku());
    }
    List<ReservationLine> canonical = new ArrayList<>(merged.size());
    merged.forEach((sku, qty) -> canonical.add(new ReservationLine(skus.get(sku), qty)));
    return new ReservationRequest(orderId, canonical, expiresAt);
  }

  public List<Sku> skus() {
    return lines.stream().map(ReservationLine::sku).toList();
  }

  /** True if {@code other} asks for exactly the same SKUs and quantities. */
  public boolean sameLinesAs(List<ReservationLine> other) {
    return lines.equals(other);
  }
}
