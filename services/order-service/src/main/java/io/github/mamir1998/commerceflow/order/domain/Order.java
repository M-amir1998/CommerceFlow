package io.github.mamir1998.commerceflow.order.domain;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * The order aggregate: who ordered what, at which frozen prices, and where the checkout stands.
 * Immutable snapshot; state changes produce a new instance via {@link #transitionTo}.
 *
 * <p>Invariants: at least one line, unique SKUs, a single currency, and a total that equals the sum
 * of the line totals (computed here, never accepted from a client).
 */
public record Order(
    UUID id,
    String customerId,
    OrderState state,
    List<OrderLine> lines,
    Money total,
    long version,
    Instant createdAt,
    Instant updatedAt) {

  public Order {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(customerId, "customerId");
    Objects.requireNonNull(state, "state");
    Objects.requireNonNull(total, "total");
    lines = List.copyOf(lines);
    if (lines.isEmpty()) {
      throw new DomainValidationException("An order needs at least one line");
    }
    if (lines.stream().map(OrderLine::sku).distinct().count() != lines.size()) {
      throw new DomainValidationException("Order lines must have distinct SKUs");
    }
    Money computed = totalOf(lines);
    if (!computed.equals(total)) {
      throw new IllegalStateException("Stored total " + total + " != computed " + computed);
    }
  }

  /** Places a new order in PENDING with a server-computed total. */
  public static Order place(UUID id, String customerId, List<OrderLine> lines, Instant now) {
    List<OrderLine> copy = List.copyOf(lines);
    if (copy.isEmpty()) {
      throw new DomainValidationException("An order needs at least one line");
    }
    return new Order(id, customerId, OrderState.PENDING, copy, totalOf(copy), 0, now, now);
  }

  /**
   * @throws IllegalStateException if the state table forbids the move
   */
  public Order transitionTo(OrderState target, Instant now) {
    if (!state.canTransitionTo(target)) {
      throw new IllegalStateException("Illegal order transition " + state + " -> " + target);
    }
    return new Order(id, customerId, target, lines, total, version + 1, createdAt, now);
  }

  public boolean isOwnedBy(String subject) {
    return customerId.equals(subject);
  }

  private static Money totalOf(List<OrderLine> lines) {
    Money sum = Money.zero(lines.get(0).unitPrice().currency());
    for (OrderLine line : lines) {
      if (!line.unitPrice().isSameCurrency(sum)) {
        throw new DomainValidationException("Mixed-currency orders are not supported");
      }
      sum = sum.plus(line.lineTotal());
    }
    return sum;
  }
}
