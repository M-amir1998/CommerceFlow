package io.github.mamir1998.commerceflow.inventory.adapter.in.web;

import io.github.mamir1998.commerceflow.inventory.adapter.in.web.InventoryDtos.ReservationResponse;
import io.github.mamir1998.commerceflow.inventory.adapter.in.web.InventoryDtos.ReserveRequest;
import io.github.mamir1998.commerceflow.inventory.application.InventoryService;
import io.github.mamir1998.commerceflow.inventory.application.ReservationResult;
import io.github.mamir1998.commerceflow.inventory.domain.ReservationLine;
import io.github.mamir1998.commerceflow.inventory.domain.ReservationRequest;
import io.github.mamir1998.commerceflow.inventory.domain.Sku;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Service-to-service reservation commands. In the full system the order saga sends these over Kafka
 * (milestones 5-8); the HTTP form exists for tests, demos and operator inspection. These routes are
 * never exposed through the public gateway.
 *
 * <p>Status codes: 201 when the command created a reservation (RESERVED or REJECTED; both are
 * stored decisions), 200 when it replayed an earlier decision, 409 for a different request under
 * the same order id.
 */
@RestController
@RequestMapping("/internal/v1/reservations")
class ReservationController {

  private final InventoryService inventory;

  ReservationController(InventoryService inventory) {
    this.inventory = inventory;
  }

  @PostMapping
  ResponseEntity<?> reserve(@Valid @RequestBody ReserveRequest body) {
    ReservationRequest request =
        ReservationRequest.normalize(
            body.orderId(),
            body.lines().stream()
                .map(l -> new ReservationLine(Sku.of(l.sku()), l.quantity()))
                .toList(),
            body.expiresAt());
    return toResponse(inventory.reserve(request), true);
  }

  /** Confirm: take the units out of stock. 409 RESERVATION_EXPIRED if the deadline has passed. */
  @PostMapping("/{orderId}/commit")
  ResponseEntity<?> commit(@PathVariable UUID orderId) {
    ReservationResult result = inventory.commit(orderId);
    if (result.outcome() == ReservationResult.Outcome.EXPIRED) {
      return problemWithState(
          HttpStatus.CONFLICT,
          "RESERVATION_EXPIRED",
          "The reservation deadline passed before the commit; held stock was returned",
          result);
    }
    return toResponse(result, false);
  }

  /** Give held units back. Releasing an unknown order records a tombstone (200). */
  @PostMapping("/{orderId}/release")
  ResponseEntity<?> release(@PathVariable UUID orderId) {
    return toResponse(inventory.release(orderId), false);
  }

  /** Compensation: undo a commit, putting the units back on hand exactly once. */
  @PostMapping("/{orderId}/reverse")
  ResponseEntity<?> reverse(@PathVariable UUID orderId) {
    return toResponse(inventory.reverse(orderId), false);
  }

  @GetMapping("/{orderId}")
  ResponseEntity<?> get(@PathVariable UUID orderId) {
    return inventory
        .findReservation(orderId)
        .<ResponseEntity<?>>map(
            r ->
                ResponseEntity.ok(
                    ReservationResponse.from(
                        ReservationResult.outcomeOf(r.state()).name(), false, r)))
        .orElseGet(() -> notFound(orderId));
  }

  static ResponseEntity<?> toResponse(ReservationResult result, boolean creating) {
    return switch (result.outcome()) {
      case CONFLICT ->
          problem(
              HttpStatus.CONFLICT,
              "RESERVATION_CONFLICT",
              "Order "
                  + result.reservation().orderId()
                  + " already has a reservation with different lines");
      case NOT_ALLOWED ->
          problemWithState(
              HttpStatus.CONFLICT,
              "TRANSITION_NOT_ALLOWED",
              "Not allowed in state " + result.reservation().state(),
              result);
      case NOT_FOUND -> notFound(null);
      default -> {
        ReservationResponse body = ReservationResponse.from(result);
        if (creating && !result.replayed()) {
          yield ResponseEntity.created(
                  URI.create("/internal/v1/reservations/" + result.reservation().orderId()))
              .body(body);
        }
        yield ResponseEntity.ok(body);
      }
    };
  }

  private static ResponseEntity<?> notFound(UUID orderId) {
    return problem(
        HttpStatus.NOT_FOUND,
        "RESERVATION_NOT_FOUND",
        orderId == null ? "No reservation for this order" : "No reservation for order " + orderId);
  }

  static ResponseEntity<ProblemDetail> problem(HttpStatus status, String code, String detail) {
    return ResponseEntity.status(status).body(ApiExceptionHandler.problem(status, code, detail));
  }

  private static ResponseEntity<ProblemDetail> problemWithState(
      HttpStatus status, String code, String detail, ReservationResult result) {
    ProblemDetail pd = ApiExceptionHandler.problem(status, code, detail);
    pd.setProperty("state", result.reservation().state().name());
    return ResponseEntity.status(status).body(pd);
  }
}
