package io.github.mamir1998.commerceflow.order.adapter.in.web;

import io.github.mamir1998.commerceflow.order.adapter.in.web.OrderDtos.OrderPageResponse;
import io.github.mamir1998.commerceflow.order.adapter.in.web.OrderDtos.OrderResponse;
import io.github.mamir1998.commerceflow.order.adapter.in.web.OrderDtos.PlaceOrderRequest;
import io.github.mamir1998.commerceflow.order.application.OrderCursor;
import io.github.mamir1998.commerceflow.order.application.OrderService;
import io.github.mamir1998.commerceflow.order.application.OrderService.OrderPage;
import io.github.mamir1998.commerceflow.order.application.OrderService.PlaceOrderResult;
import io.github.mamir1998.commerceflow.order.application.Requester;
import io.github.mamir1998.commerceflow.order.domain.IdempotencyKey;
import io.github.mamir1998.commerceflow.order.domain.OrderRequest;
import io.github.mamir1998.commerceflow.order.domain.Sku;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Checkout API. Authorization rules are in {@code SecurityConfig}; ownership in the service. */
@RestController
@RequestMapping("/api/v1/orders")
class OrderController {

  static final String IDEMPOTENCY_KEY = "Idempotency-Key";
  static final String REPLAYED = "Idempotent-Replayed";

  private final OrderService orders;

  OrderController(OrderService orders) {
    this.orders = orders;
  }

  /**
   * Places an order. Always {@code 202 Accepted} with {@code Location}: the order is stored in
   * PENDING and completes asynchronously. A retry with the same key and body returns the same order
   * with {@code Idempotent-Replayed: true}; the same key with a different body is 409.
   */
  @PostMapping
  ResponseEntity<OrderResponse> place(
      Authentication auth,
      @RequestHeader(name = IDEMPOTENCY_KEY, required = false) String rawKey,
      @Valid @RequestBody PlaceOrderRequest body) {
    if (rawKey == null) {
      throw new MissingIdempotencyKeyException();
    }
    OrderRequest request =
        OrderRequest.normalize(
            body.items().stream()
                .map(i -> new OrderRequest.Item(Sku.of(i.sku()), i.quantity()))
                .toList());
    PlaceOrderResult result = orders.place(requester(auth), new IdempotencyKey(rawKey), request);
    return ResponseEntity.accepted()
        .location(URI.create("/api/v1/orders/" + result.order().id()))
        .header(REPLAYED, Boolean.toString(result.replayed()))
        .body(OrderResponse.from(result.order()));
  }

  @GetMapping("/{orderId}")
  OrderResponse get(Authentication auth, @PathVariable UUID orderId) {
    return OrderResponse.from(orders.get(requester(auth), orderId));
  }

  /** The caller's own order history, newest first, keyset-paginated via {@code cursor}. */
  @GetMapping
  OrderPageResponse history(
      Authentication auth,
      @RequestParam(required = false) String cursor,
      @RequestParam(required = false) Integer limit) {
    OrderPage page =
        orders.history(
            requester(auth), Optional.ofNullable(cursor).map(OrderCursor::decode), limit);
    return new OrderPageResponse(
        page.orders().stream().map(OrderResponse::from).toList(),
        page.next().map(OrderCursor::encode).orElse(null));
  }

  private static Requester requester(Authentication auth) {
    boolean admin =
        auth.getAuthorities().stream()
            .anyMatch(a -> "ROLE_operations-admin".equals(a.getAuthority()));
    return new Requester(auth.getName(), admin);
  }

  static final class MissingIdempotencyKeyException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    MissingIdempotencyKeyException() {
      super("The Idempotency-Key header is required; send a unique value per intended order");
    }
  }
}
