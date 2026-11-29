package io.github.mamir1998.commerceflow.order.application;

import io.github.mamir1998.commerceflow.messaging.OutboxMessage;
import io.github.mamir1998.commerceflow.order.domain.Order;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Port for order persistence. Methods must be called inside a transaction from the service. */
public interface OrderRepository {

  /** A remembered Idempotency-Key: which order it created, and for which canonical request. */
  record IdempotencyRecord(UUID orderId, String requestHash) {}

  /**
   * Claims {@code (customerId, keyHash)} with {@code INSERT ... ON CONFLICT DO NOTHING}. A
   * concurrent claim of the same key waits until the other transaction finishes and then returns
   * false; this transaction stays usable (it is not aborted by a unique violation).
   *
   * @return true if this transaction now owns the key
   */
  boolean claimIdempotencyKey(
      String customerId,
      String keyHash,
      String requestHash,
      UUID orderId,
      Instant now,
      Instant expiresAt);

  Optional<IdempotencyRecord> findIdempotencyRecord(String customerId, String keyHash);

  void insertOrder(Order order);

  void insertOutbox(OutboxMessage message);

  Optional<Order> findOrder(UUID orderId);

  /**
   * Keyset page of one customer's orders, newest first.
   *
   * @param after continue after this position (exclusive), or empty for the first page
   */
  List<Order> findOrdersByCustomer(String customerId, Optional<OrderCursor> after, int limit);
}
