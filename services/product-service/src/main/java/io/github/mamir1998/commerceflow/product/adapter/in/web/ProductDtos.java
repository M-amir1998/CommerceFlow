package io.github.mamir1998.commerceflow.product.adapter.in.web;

import io.github.mamir1998.commerceflow.product.application.PageResult;
import io.github.mamir1998.commerceflow.product.domain.Money;
import io.github.mamir1998.commerceflow.product.domain.Product;
import io.github.mamir1998.commerceflow.product.domain.ProductStatus;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * JSON request and response shapes. They are separate from the domain so that the API contract can
 * stay stable while the domain evolves, and so that clients can only send the fields listed here
 * (unknown JSON properties are rejected, which prevents mass assignment of fields such as {@code
 * version} or {@code status}).
 */
final class ProductDtos {

  private ProductDtos() {}

  /**
   * Money on the wire: integer minor units plus ISO currency code, e.g. {@code {"amountMinor":
   * 1299, "currency": "EUR"}} for EUR 12.99. No floating point anywhere.
   */
  record MoneyDto(
      @NotNull @Positive Long amountMinor, @NotNull @Pattern(regexp = "[A-Z]{3}") String currency) {

    static MoneyDto from(Money money) {
      return new MoneyDto(money.minorUnits(), money.currency().getCurrencyCode());
    }
  }

  record CreateProductRequest(
      @NotBlank @Size(max = 40) String sku,
      @NotBlank @Size(max = 200) String name,
      @NotNull @Valid MoneyDto price) {}

  record UpdateProductRequest(
      @NotBlank @Size(max = 200) String name, @NotNull @Valid MoneyDto price) {}

  record ProductResponse(
      UUID id,
      String sku,
      String name,
      MoneyDto price,
      ProductStatus status,
      long version,
      Instant createdAt,
      Instant updatedAt) {

    static ProductResponse from(Product p) {
      return new ProductResponse(
          p.id(),
          p.sku().value(),
          p.name(),
          MoneyDto.from(p.price()),
          p.status(),
          p.version(),
          p.createdAt(),
          p.updatedAt());
    }
  }

  record PageResponse<T>(List<T> items, int page, int size, long totalItems, long totalPages) {

    PageResponse {
      items = List.copyOf(items);
    }

    static PageResponse<ProductResponse> from(PageResult<Product> result) {
      PageResult<ProductResponse> mapped = result.map(ProductResponse::from);
      return new PageResponse<>(
          mapped.items(), mapped.page(), mapped.size(), mapped.totalItems(), mapped.totalPages());
    }
  }
}
