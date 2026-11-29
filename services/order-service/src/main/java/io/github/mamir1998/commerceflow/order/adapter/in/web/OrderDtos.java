package io.github.mamir1998.commerceflow.order.adapter.in.web;

import io.github.mamir1998.commerceflow.order.domain.Money;
import io.github.mamir1998.commerceflow.order.domain.Order;
import io.github.mamir1998.commerceflow.order.domain.OrderLine;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * JSON shapes of the order API. The request has no price, total, customer or status field, and
 * unknown fields are rejected, so a client cannot set any of them.
 */
final class OrderDtos {

  private OrderDtos() {}

  record ItemDto(
      @NotBlank @Size(max = 40) String sku,
      @NotNull @Min(1) @Max(OrderLine.MAX_QUANTITY) Integer quantity) {}

  record PlaceOrderRequest(@NotEmpty @Size(max = 50) List<@Valid @NotNull ItemDto> items) {}

  record MoneyDto(long amountMinor, String currency) {
    static MoneyDto from(Money m) {
      return new MoneyDto(m.minorUnits(), m.currency().getCurrencyCode());
    }
  }

  record LineDto(String sku, int quantity, MoneyDto unitPrice, MoneyDto lineTotal) {
    static LineDto from(OrderLine l) {
      return new LineDto(
          l.sku().value(),
          l.quantity(),
          MoneyDto.from(l.unitPrice()),
          MoneyDto.from(l.lineTotal()));
    }
  }

  /** Safe status view: no customer identity, no internal ids beyond the order's own. */
  record OrderResponse(
      UUID id,
      String state,
      MoneyDto total,
      List<LineDto> lines,
      Instant createdAt,
      Instant updatedAt) {

    static OrderResponse from(Order o) {
      return new OrderResponse(
          o.id(),
          o.state().name(),
          MoneyDto.from(o.total()),
          o.lines().stream().map(LineDto::from).toList(),
          o.createdAt(),
          o.updatedAt());
    }
  }

  /**
   * @param nextCursor opaque token for the next (older) page; null on the last page
   */
  record OrderPageResponse(List<OrderResponse> items, String nextCursor) {
    OrderPageResponse {
      items = List.copyOf(items);
    }
  }
}
