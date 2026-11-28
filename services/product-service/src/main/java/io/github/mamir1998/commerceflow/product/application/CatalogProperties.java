package io.github.mamir1998.commerceflow.product.application;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Typed catalog configuration, validated at startup: the service refuses to start with an invalid
 * currency or inconsistent page sizes instead of failing on the first request.
 *
 * @param currency the single ISO-4217 currency the MVP accepts (no FX, no mixed-currency orders)
 * @param defaultPageSize page size when the client does not send one
 * @param maxPageSize upper bound on client-requested page sizes
 * @param maxPageNumber upper bound on the page number, to bound {@code OFFSET} cost
 */
@Validated
@ConfigurationProperties("commerceflow.catalog")
public record CatalogProperties(
    @NotNull @Pattern(regexp = "[A-Z]{3}") String currency,
    @Min(1) @Max(200) int defaultPageSize,
    @Min(1) @Max(200) int maxPageSize,
    @Min(0) @Max(100_000) int maxPageNumber) {

  @AssertTrue(message = "defaultPageSize must not exceed maxPageSize")
  public boolean isDefaultWithinMax() {
    return defaultPageSize <= maxPageSize;
  }
}
