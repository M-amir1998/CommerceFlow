package io.github.mamir1998.commerceflow.inventory.adapter.in.web;

import io.github.mamir1998.commerceflow.inventory.application.ReservationResult;
import io.github.mamir1998.commerceflow.inventory.domain.Reservation;
import io.github.mamir1998.commerceflow.inventory.domain.ReservationLine;
import io.github.mamir1998.commerceflow.inventory.domain.StockItem;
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
 * JSON shapes of the inventory API. Unknown JSON properties are rejected (see application.yaml).
 */
final class InventoryDtos {

  private InventoryDtos() {}

  record LineDto(
      @NotBlank @Size(max = 40) String sku,
      @NotNull @Min(1) @Max(ReservationLine.MAX_QUANTITY) Integer quantity) {

    static LineDto from(ReservationLine line) {
      return new LineDto(line.sku().value(), line.quantity());
    }
  }

  record ReserveRequest(
      @NotNull UUID orderId,
      @NotEmpty @Size(max = 50) List<@Valid @NotNull LineDto> lines,
      @NotNull Instant expiresAt) {}

  /**
   * @param outcome result of this call (see {@code ReservationResult.Outcome})
   * @param replayed true if the command had already been applied and nothing changed now
   */
  record ReservationResponse(
      String outcome,
      boolean replayed,
      UUID reservationId,
      UUID orderId,
      String state,
      String rejectReason,
      List<LineDto> lines,
      Instant expiresAt,
      Instant createdAt,
      Instant updatedAt) {

    static ReservationResponse from(ReservationResult result) {
      return from(result.outcome().name(), result.replayed(), result.reservation());
    }

    static ReservationResponse from(String outcome, boolean replayed, Reservation r) {
      return new ReservationResponse(
          outcome,
          replayed,
          r.id(),
          r.orderId(),
          r.state().name(),
          r.rejectReason().map(Enum::name).orElse(null),
          r.lines().stream().map(LineDto::from).toList(),
          r.expiresAt().orElse(null),
          r.createdAt(),
          r.updatedAt());
    }
  }

  record ReceiveRequest(
      @NotNull @Min(1) @Max(1_000_000) Integer quantity,
      @NotBlank @Size(max = 200) String reason) {}

  record AdjustRequest(
      @NotNull @Min(-1_000_000) @Max(1_000_000) Integer delta,
      @NotBlank @Size(max = 200) String reason) {}

  record StockResponse(
      String sku, int onHand, int reserved, int available, long version, Instant updatedAt) {

    static StockResponse from(StockItem item) {
      return new StockResponse(
          item.sku().value(),
          item.level().onHand(),
          item.level().reserved(),
          item.level().available(),
          item.version(),
          item.updatedAt());
    }
  }
}
