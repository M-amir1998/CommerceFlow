package io.github.mamir1998.commerceflow.inventory.application;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Typed, validated inventory configuration. Invalid values stop the service at startup.
 *
 * @param maxReservationTtl how far in the future a reservation deadline may be; bounds how long
 *     stock can be held by an order that never completes
 * @param retry bounded retry for lock conflicts (deadlock, lock timeout)
 * @param expiry the background worker that returns stock from overdue reservations
 */
@Validated
@ConfigurationProperties("commerceflow.inventory")
public record InventoryProperties(
    @NotNull Duration maxReservationTtl,
    @Valid @NotNull Retry retry,
    @Valid @NotNull Expiry expiry) {

  /**
   * @param maxAttempts total attempts per operation, including the first
   */
  public record Retry(@Min(1) @Max(10) int maxAttempts) {}

  /**
   * @param enabled whether the scheduled trigger runs (integration tests call the worker directly)
   * @param interval pause between scans
   * @param batchSize maximum reservations expired per scan
   */
  public record Expiry(
      boolean enabled, @NotNull Duration interval, @Min(1) @Max(1000) int batchSize) {}
}
