package io.github.mamir1998.commerceflow.payment.application;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Payment configuration.
 *
 * @param lease how long the processing instance owns an operation during its provider call; the
 *     reconciler only touches operations whose lease expired (crash recovery)
 * @param reconcilerEnabled whether the scheduled reconciler runs (tests call it directly)
 * @param reconcileInterval pause between reconciler runs
 * @param reconcileBatch operations claimed per run
 * @param backoffBase first retry delay; doubles per attempt
 * @param backoffMax cap on the retry delay
 * @param escalateAfterAttempts after this many failed reconciliation attempts the order is sent to
 *     manual review ({@code PaymentOutcomeUnknown}); reconciliation itself continues
 */
@Validated
@ConfigurationProperties("commerceflow.payments")
public record PaymentProperties(
    @NotNull Duration lease,
    boolean reconcilerEnabled,
    @NotNull Duration reconcileInterval,
    @Min(1) @Max(500) int reconcileBatch,
    @NotNull Duration backoffBase,
    @NotNull Duration backoffMax,
    @Min(1) @Max(100) int escalateAfterAttempts) {}
