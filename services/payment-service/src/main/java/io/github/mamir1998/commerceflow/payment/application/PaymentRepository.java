package io.github.mamir1998.commerceflow.payment.application;

import io.github.mamir1998.commerceflow.payment.domain.OperationKind;
import io.github.mamir1998.commerceflow.payment.domain.OperationStatus;
import io.github.mamir1998.commerceflow.payment.domain.PaymentOperation;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Port for payment persistence. Methods run inside transactions opened by the application. */
public interface PaymentRepository {

  /** An operation together with the command that requested it (for reply correlation). */
  record StoredOperation(PaymentOperation operation, UUID correlationId, UUID commandEventId) {}

  Optional<StoredOperation> lockOperation(UUID operationId);

  /**
   * Inserts a new operation (PENDING with a lease, or FAILED directly when a guard rejected it).
   */
  void insert(
      PaymentOperation operation,
      UUID correlationId,
      UUID commandEventId,
      Optional<Instant> leaseUntil,
      Instant nextCheckAt,
      Instant now);

  /**
   * True if a child of {@code kind} exists for the parent that is pending, unknown or succeeded.
   */
  boolean hasLiveChild(UUID parentOperationId, OperationKind kind);

  /** Sum of refund amounts of the capture that are pending, unknown or succeeded. */
  long liveRefundTotal(UUID captureOperationId);

  /**
   * Settles an unsettled operation (status PENDING or UNKNOWN). Guarded, so the handler and the
   * reconciler can never both settle it.
   *
   * @return true if this call settled it
   */
  boolean settle(
      UUID operationId,
      OperationStatus status,
      Optional<String> providerReference,
      Optional<String> failureReason,
      Instant now);

  /** PENDING to UNKNOWN after an ambiguous provider timeout; the reconciler takes over. */
  void markUnknown(UUID operationId, Instant nextCheckAt, Instant now);

  /** Releases the lease and schedules the next reconciliation attempt; status unchanged. */
  void reschedule(UUID operationId, Instant nextCheckAt, Instant now);

  /**
   * Claims due unsettled operations whose lease expired ({@code FOR UPDATE SKIP LOCKED}), sets a
   * new lease and increments attempts.
   */
  List<StoredOperation> claimUnsettled(Instant now, Instant leaseUntil, int limit);

  /** Marks the operation as escalated once; returns false if it already was. */
  boolean markEscalated(UUID operationId, Instant now);

  void appendLedger(PaymentOperation operation, String entryType, Instant now);

  List<PaymentOperation> findByOrder(UUID orderId);

  /** Ledger lines of an order: entry type and amount, oldest first. */
  List<LedgerLine> ledgerOf(UUID orderId);

  record LedgerLine(
      UUID operationId, String entryType, long amountMinor, String currency, Instant at) {}
}
