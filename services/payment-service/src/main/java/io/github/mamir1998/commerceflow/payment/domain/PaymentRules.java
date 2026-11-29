package io.github.mamir1998.commerceflow.payment.domain;

import java.util.Optional;

/**
 * Money guards, checked before any provider call. A violation is a definite business failure
 * (nothing is sent to the provider) and is reported with a stable reason code. The database adds
 * unique indexes for "one live capture/void per authorization" as a safety net under races.
 */
public final class PaymentRules {

  private PaymentRules() {}

  /**
   * @param authorization the authorization being captured, if it exists
   * @param liveCaptureExists another capture of it is pending, unknown or succeeded
   * @param liveVoidExists a void of it is pending, unknown or succeeded
   */
  public static Optional<String> captureProblem(
      Optional<PaymentOperation> authorization,
      long amountMinor,
      String currency,
      boolean liveCaptureExists,
      boolean liveVoidExists) {
    if (authorization.isEmpty() || authorization.get().kind() != OperationKind.AUTHORIZE) {
      return Optional.of("UNKNOWN_AUTHORIZATION");
    }
    PaymentOperation auth = authorization.get();
    if (auth.status() != OperationStatus.SUCCEEDED) {
      return Optional.of("AUTHORIZATION_NOT_SUCCEEDED");
    }
    if (liveVoidExists) {
      return Optional.of("AUTHORIZATION_VOIDED");
    }
    if (liveCaptureExists) {
      return Optional.of("ALREADY_CAPTURED");
    }
    if (!auth.currency().equals(currency)) {
      return Optional.of("CURRENCY_MISMATCH");
    }
    if (amountMinor <= 0 || amountMinor > auth.amountMinor()) {
      return Optional.of("AMOUNT_EXCEEDS_AUTHORIZATION");
    }
    return Optional.empty();
  }

  public static Optional<String> voidProblem(
      Optional<PaymentOperation> authorization, boolean liveCaptureExists, boolean liveVoidExists) {
    if (authorization.isEmpty() || authorization.get().kind() != OperationKind.AUTHORIZE) {
      return Optional.of("UNKNOWN_AUTHORIZATION");
    }
    if (authorization.get().status() != OperationStatus.SUCCEEDED) {
      return Optional.of("AUTHORIZATION_NOT_SUCCEEDED");
    }
    if (liveCaptureExists) {
      return Optional.of("ALREADY_CAPTURED");
    }
    if (liveVoidExists) {
      return Optional.of("ALREADY_VOIDED");
    }
    return Optional.empty();
  }

  /**
   * @param refundedOrPendingMinor sum of refunds of this capture that are pending, unknown or
   *     succeeded; counted conservatively so two in-flight refunds cannot together exceed it
   */
  public static Optional<String> refundProblem(
      Optional<PaymentOperation> capture,
      long amountMinor,
      String currency,
      long refundedOrPendingMinor) {
    if (capture.isEmpty() || capture.get().kind() != OperationKind.CAPTURE) {
      return Optional.of("UNKNOWN_CAPTURE");
    }
    PaymentOperation cap = capture.get();
    if (cap.status() != OperationStatus.SUCCEEDED) {
      return Optional.of("CAPTURE_NOT_SUCCEEDED");
    }
    if (!cap.currency().equals(currency)) {
      return Optional.of("CURRENCY_MISMATCH");
    }
    if (amountMinor <= 0
        || Math.addExact(refundedOrPendingMinor, amountMinor) > cap.amountMinor()) {
      return Optional.of("REFUND_EXCEEDS_CAPTURE");
    }
    return Optional.empty();
  }
}
