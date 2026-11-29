package io.github.mamir1998.commerceflow.order.application.saga;

import io.github.mamir1998.commerceflow.order.application.saga.CheckoutSaga.SagaState;
import io.github.mamir1998.commerceflow.order.domain.Order;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Persistence of saga state (stored on the order row). Callers run inside a transaction; {@link
 * #lock} takes the order row lock, which serializes every writer of one order's saga (event
 * handler, deadline worker, operator retry) and therefore also the order of its outbox messages.
 */
public interface SagaRepository {

  /** An order with its saga state. */
  record SagaRecord(
      Order order,
      SagaState saga,
      Instant reservationExpiresAt,
      Optional<Instant> stepDeadlineAt) {}

  /** {@code SELECT ... FOR UPDATE} on the order row, then loads order and saga state. */
  Optional<SagaRecord> lock(UUID orderId);

  /** Initializes saga columns when the order is placed (same transaction as the insert). */
  void start(UUID orderId, Instant reservationExpiresAt, Instant stepDeadlineAt);

  /**
   * Persists the saga's next state and bumps the order version.
   *
   * @param stepDeadlineAt empty when the saga reached a state that waits for nothing
   * @return the order's new version (used as aggregate version of emitted messages)
   */
  long save(
      UUID orderId,
      SagaState next,
      Optional<Instant> stepDeadlineAt,
      Optional<UUID> lastEventId,
      Instant now);

  /** Orders whose running saga step is overdue, oldest deadline first. */
  List<UUID> overdue(Instant now, int limit);

  void audit(UUID orderId, String actor, String action, String detail, Instant now);

  /** Audit trail of an order, oldest first. */
  List<AuditEntry> auditTrail(UUID orderId);

  record AuditEntry(String actor, String action, String detail, Instant at) {}
}
