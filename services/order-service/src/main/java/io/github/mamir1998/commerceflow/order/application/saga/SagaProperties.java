package io.github.mamir1998.commerceflow.order.application.saga;

import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Saga timing. Step deadlines are a <em>backstop</em> for lost messages: normally every step is
 * answered within milliseconds, and an unresolvable payment arrives as {@code
 * PaymentOutcomeUnknown} from the payment service long before a saga budget runs out.
 *
 * @param reservationTtl how long inventory holds stock for an order. Must exceed the time the saga
 *     may need up to the stock commit, and must not exceed inventory's maximum TTL (1 h).
 * @param stepTimeout first deadline for an unanswered step; doubles per re-send up to {@code
 *     maxStepTimeout}
 * @param budget re-sends per step before the saga gives up on automatic progress
 */
@Validated
@ConfigurationProperties("commerceflow.saga")
public record SagaProperties(
    @NotNull Duration reservationTtl,
    @NotNull Duration stepTimeout,
    @NotNull Duration maxStepTimeout,
    @Valid @NotNull Budget budget,
    boolean deadlineWorkerEnabled,
    @NotNull Duration deadlineInterval,
    @Min(1) @Max(500) int deadlineBatch) {

  public record Budget(
      @Min(1) int reserving,
      @Min(1) int authorizing,
      @Min(1) int committing,
      @Min(1) int capturing,
      @Min(1) int compensating) {}

  @AssertTrue(message = "reservationTtl must be between 5 minutes and 1 hour (inventory's maximum)")
  public boolean isReservationTtlValid() {
    return reservationTtl != null
        && reservationTtl.compareTo(Duration.ofMinutes(5)) >= 0
        && reservationTtl.compareTo(Duration.ofHours(1)) <= 0;
  }

  /** Deadline for the next wait after {@code attempts} re-sends: doubles, capped. */
  public Duration timeoutAfter(int attempts) {
    long base = stepTimeout.toMillis();
    long scaled = base << Math.min(Math.max(attempts, 0), 16);
    return Duration.ofMillis(Math.min(scaled, maxStepTimeout.toMillis()));
  }
}
