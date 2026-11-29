package io.github.mamir1998.commerceflow.payment.application;

import io.github.mamir1998.commerceflow.payment.domain.OperationKind;
import java.util.Optional;
import java.util.UUID;

/**
 * Port to the (simulated) external payment provider. The contract mirrors what real providers offer
 * and what this system relies on:
 *
 * <ul>
 *   <li><b>Idempotency by operation id:</b> executing the same operation id again never applies a
 *       second effect; it returns the stored result.
 *   <li><b>Lookup by operation id:</b> after a lost response, the caller can ask what happened.
 * </ul>
 *
 * Exactly-once effects are <em>not</em> assumed from arbitrary providers; this contract is what
 * makes them achievable here, and the simulator implements it.
 */
public interface PaymentProvider {

  record ProviderRequest(
      UUID operationId,
      OperationKind kind,
      UUID orderId,
      Optional<UUID> parentOperationId,
      long amountMinor,
      String currency) {}

  /**
   * @param approved true if the provider applied the operation
   * @param reference provider reference (always present, also for declines)
   * @param declineReason reason code when not approved
   */
  record ProviderResult(
      UUID operationId, boolean approved, String reference, Optional<String> declineReason) {}

  /**
   * @throws ProviderTimeoutException outcome unknown: the provider may or may not have applied it
   * @throws ProviderUnavailableException the provider definitely did not apply it
   */
  ProviderResult execute(ProviderRequest request);

  /**
   * @return the provider's record of the operation, or empty if it never received it
   * @throws ProviderUnavailableException if the provider cannot answer now
   */
  Optional<ProviderResult> lookup(UUID operationId);

  /**
   * The call timed out after being sent: the effect may or may not exist. Reconcile, never assume.
   */
  class ProviderTimeoutException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public ProviderTimeoutException(String message) {
      super(message);
    }
  }

  /** The provider rejected the connection before doing anything; safe to retry later. */
  class ProviderUnavailableException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public ProviderUnavailableException(String message) {
      super(message);
    }
  }
}
