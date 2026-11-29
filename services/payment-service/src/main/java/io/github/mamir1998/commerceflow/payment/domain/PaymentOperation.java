package io.github.mamir1998.commerceflow.payment.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Snapshot of a stored payment operation.
 *
 * @param parentOperationId the authorization (for capture/void) or capture (for refund)
 */
public record PaymentOperation(
    UUID operationId,
    UUID orderId,
    OperationKind kind,
    Optional<UUID> parentOperationId,
    long amountMinor,
    String currency,
    OperationStatus status,
    Optional<String> providerReference,
    Optional<String> failureReason,
    int attempts,
    Optional<Instant> escalatedAt,
    Instant createdAt) {

  public PaymentOperation {
    Objects.requireNonNull(operationId, "operationId");
    Objects.requireNonNull(orderId, "orderId");
    Objects.requireNonNull(kind, "kind");
    Objects.requireNonNull(parentOperationId, "parentOperationId");
    Objects.requireNonNull(currency, "currency");
    Objects.requireNonNull(status, "status");
    Objects.requireNonNull(providerReference, "providerReference");
    Objects.requireNonNull(failureReason, "failureReason");
    Objects.requireNonNull(escalatedAt, "escalatedAt");
    Objects.requireNonNull(createdAt, "createdAt");
    if (amountMinor < 0) {
      throw new IllegalArgumentException("amount must not be negative");
    }
  }
}
