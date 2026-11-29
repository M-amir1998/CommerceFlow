package io.github.mamir1998.commerceflow.order.application;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Typed, validated order configuration.
 *
 * @param currency the single currency orders are accepted in; catalog prices in any other currency
 *     make the product unavailable for ordering
 * @param idempotencyRetention how long an Idempotency-Key is remembered. A retry within this window
 *     returns the original order; after it, the record may be purged and the key reused.
 * @param defaultPageSize order-history page size when the client sends none
 * @param maxPageSize upper bound on the requested page size
 */
@Validated
@ConfigurationProperties("commerceflow.orders")
public record OrderProperties(
    @NotNull @Pattern(regexp = "[A-Z]{3}") String currency,
    @NotNull Duration idempotencyRetention,
    @Min(1) @Max(100) int defaultPageSize,
    @Min(1) @Max(100) int maxPageSize) {

  @AssertTrue(message = "idempotencyRetention must be between 1 hour and 30 days")
  public boolean isRetentionReasonable() {
    return idempotencyRetention != null
        && idempotencyRetention.compareTo(Duration.ofHours(1)) >= 0
        && idempotencyRetention.compareTo(Duration.ofDays(30)) <= 0;
  }

  @AssertTrue(message = "defaultPageSize must not exceed maxPageSize")
  public boolean isDefaultWithinMax() {
    return defaultPageSize <= maxPageSize;
  }
}
