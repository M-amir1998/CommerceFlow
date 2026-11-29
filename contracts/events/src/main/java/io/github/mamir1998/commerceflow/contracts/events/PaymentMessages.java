package io.github.mamir1998.commerceflow.contracts.events;

import static io.github.mamir1998.commerceflow.contracts.events.Require.isoCurrency;
import static io.github.mamir1998.commerceflow.contracts.events.Require.positive;
import static io.github.mamir1998.commerceflow.contracts.events.Require.present;
import static io.github.mamir1998.commerceflow.contracts.events.Require.text;

import java.util.UUID;

/**
 * Payment commands ({@link Topics#PAYMENT_COMMANDS}) and facts ({@link Topics#PAYMENT_EVENTS}),
 * schema version 1. Payments are simulated: no card data ever appears in a message.
 *
 * <p>Every command carries an {@code operationId} chosen by the order saga and kept across retries.
 * The payment service and its provider deduplicate on it, so a redelivered or retried command can
 * never charge twice.
 *
 * <p>Results distinguish three cases: success, a definite business outcome (declined, or failed
 * with nothing charged), and {@code PaymentOutcomeUnknown}, where the provider could not confirm
 * what happened. Unknown must never be treated as failure: the order goes to manual review until
 * reconciliation settles it.
 */
public final class PaymentMessages {

  private PaymentMessages() {}

  // ---- commands ----

  public record AuthorizePayment(
      UUID orderId, UUID operationId, long amountMinor, String currency) {
    public AuthorizePayment {
      present(orderId, "orderId");
      present(operationId, "operationId");
      positive(amountMinor, "amountMinor");
      isoCurrency(currency);
    }
  }

  /**
   * @param authorizationId the operation id of the authorization being captured
   */
  public record CapturePayment(
      UUID orderId, UUID operationId, UUID authorizationId, long amountMinor, String currency) {
    public CapturePayment {
      present(orderId, "orderId");
      present(operationId, "operationId");
      present(authorizationId, "authorizationId");
      positive(amountMinor, "amountMinor");
      isoCurrency(currency);
    }
  }

  public record VoidPayment(UUID orderId, UUID operationId, UUID authorizationId) {
    public VoidPayment {
      present(orderId, "orderId");
      present(operationId, "operationId");
      present(authorizationId, "authorizationId");
    }
  }

  /**
   * @param captureId the operation id of the capture being refunded
   */
  public record RefundPayment(
      UUID orderId, UUID operationId, UUID captureId, long amountMinor, String currency) {
    public RefundPayment {
      present(orderId, "orderId");
      present(operationId, "operationId");
      present(captureId, "captureId");
      positive(amountMinor, "amountMinor");
      isoCurrency(currency);
    }
  }

  // ---- facts ----

  public record PaymentAuthorized(UUID orderId, UUID operationId, String providerReference) {
    public PaymentAuthorized {
      present(orderId, "orderId");
      present(operationId, "operationId");
      text(providerReference, "providerReference");
    }
  }

  /**
   * @param reason simulated decline code, e.g. {@code INSUFFICIENT_FUNDS}
   */
  public record PaymentDeclined(UUID orderId, UUID operationId, String reason) {
    public PaymentDeclined {
      present(orderId, "orderId");
      present(operationId, "operationId");
      text(reason, "reason");
    }
  }

  public record PaymentCaptured(UUID orderId, UUID operationId, String providerReference) {
    public PaymentCaptured {
      present(orderId, "orderId");
      present(operationId, "operationId");
      text(providerReference, "providerReference");
    }
  }

  public record PaymentVoided(UUID orderId, UUID operationId) {
    public PaymentVoided {
      present(orderId, "orderId");
      present(operationId, "operationId");
    }
  }

  public record PaymentRefunded(UUID orderId, UUID operationId) {
    public PaymentRefunded {
      present(orderId, "orderId");
      present(operationId, "operationId");
    }
  }

  /**
   * The operation definitely did not take effect (nothing was charged or changed), for example a
   * rejected capture or an exhausted retry budget before the provider was reached.
   *
   * @param operation {@code AUTHORIZE}, {@code CAPTURE}, {@code VOID} or {@code REFUND}
   */
  public record PaymentOperationFailed(
      UUID orderId, UUID operationId, String operation, String reason) {
    public PaymentOperationFailed {
      present(orderId, "orderId");
      present(operationId, "operationId");
      text(operation, "operation");
      text(reason, "reason");
    }
  }

  /** The provider's answer is unknown (e.g. timeout after sending). Not a failure; reconcile. */
  public record PaymentOutcomeUnknown(UUID orderId, UUID operationId, String operation) {
    public PaymentOutcomeUnknown {
      present(orderId, "orderId");
      present(operationId, "operationId");
      text(operation, "operation");
    }
  }
}
