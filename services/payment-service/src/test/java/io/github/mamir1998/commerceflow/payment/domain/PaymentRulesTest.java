package io.github.mamir1998.commerceflow.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class PaymentRulesTest {

  private static PaymentOperation op(OperationKind kind, OperationStatus status, long amount) {
    return new PaymentOperation(
        UUID.randomUUID(),
        UUID.randomUUID(),
        kind,
        kind == OperationKind.AUTHORIZE ? Optional.empty() : Optional.of(UUID.randomUUID()),
        amount,
        "EUR",
        status,
        Optional.empty(),
        Optional.empty(),
        0,
        Optional.empty(),
        Instant.parse("2026-06-01T10:00:00Z"));
  }

  private static final Optional<PaymentOperation> AUTH =
      Optional.of(op(OperationKind.AUTHORIZE, OperationStatus.SUCCEEDED, 1000));

  @Test
  void captureWithinTheAuthorizationIsAllowedOnce() {
    assertThat(PaymentRules.captureProblem(AUTH, 1000, "EUR", false, false)).isEmpty();
    assertThat(PaymentRules.captureProblem(AUTH, 400, "EUR", false, false)).isEmpty();
    assertThat(PaymentRules.captureProblem(AUTH, 1000, "EUR", true, false))
        .contains("ALREADY_CAPTURED");
  }

  @Test
  void captureNeverExceedsTheAuthorization() {
    assertThat(PaymentRules.captureProblem(AUTH, 1001, "EUR", false, false))
        .contains("AMOUNT_EXCEEDS_AUTHORIZATION");
    assertThat(PaymentRules.captureProblem(AUTH, 0, "EUR", false, false))
        .contains("AMOUNT_EXCEEDS_AUTHORIZATION");
    assertThat(PaymentRules.captureProblem(AUTH, 500, "USD", false, false))
        .contains("CURRENCY_MISMATCH");
  }

  @Test
  void captureRequiresASucceededUnvoidedAuthorization() {
    assertThat(PaymentRules.captureProblem(Optional.empty(), 100, "EUR", false, false))
        .contains("UNKNOWN_AUTHORIZATION");
    assertThat(
            PaymentRules.captureProblem(
                Optional.of(op(OperationKind.AUTHORIZE, OperationStatus.DECLINED, 1000)),
                100,
                "EUR",
                false,
                false))
        .contains("AUTHORIZATION_NOT_SUCCEEDED");
    assertThat(
            PaymentRules.captureProblem(
                Optional.of(op(OperationKind.AUTHORIZE, OperationStatus.UNKNOWN, 1000)),
                100,
                "EUR",
                false,
                false))
        .contains("AUTHORIZATION_NOT_SUCCEEDED");
    assertThat(PaymentRules.captureProblem(AUTH, 100, "EUR", false, true))
        .contains("AUTHORIZATION_VOIDED");
  }

  @Test
  void voidOnlyBeforeCaptureAndOnlyOnce() {
    assertThat(PaymentRules.voidProblem(AUTH, false, false)).isEmpty();
    assertThat(PaymentRules.voidProblem(AUTH, true, false)).contains("ALREADY_CAPTURED");
    assertThat(PaymentRules.voidProblem(AUTH, false, true)).contains("ALREADY_VOIDED");
  }

  @Test
  void refundsNeverExceedTheCapturedAmountIncludingInFlightRefunds() {
    Optional<PaymentOperation> capture =
        Optional.of(op(OperationKind.CAPTURE, OperationStatus.SUCCEEDED, 1000));

    assertThat(PaymentRules.refundProblem(capture, 600, "EUR", 0)).isEmpty();
    assertThat(PaymentRules.refundProblem(capture, 400, "EUR", 600)).isEmpty();
    assertThat(PaymentRules.refundProblem(capture, 401, "EUR", 600))
        .contains("REFUND_EXCEEDS_CAPTURE");
    assertThat(PaymentRules.refundProblem(Optional.empty(), 1, "EUR", 0))
        .contains("UNKNOWN_CAPTURE");
    assertThat(
            PaymentRules.refundProblem(
                Optional.of(op(OperationKind.CAPTURE, OperationStatus.PENDING, 1000)), 1, "EUR", 0))
        .contains("CAPTURE_NOT_SUCCEEDED");
  }
}
