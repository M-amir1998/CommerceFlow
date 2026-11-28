package io.github.mamir1998.commerceflow.product.application;

import io.github.mamir1998.commerceflow.product.domain.ProductStatus;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * A validated product list query. Every value that reaches SQL is either bound as a parameter or
 * chosen from a fixed allowlist ({@link SortField}), so user input can never change the shape of
 * the SQL statement.
 *
 * @param status only products in this status, or any status if empty
 * @param skuPrefix canonical SKU prefix, or empty
 * @param minPriceMinor inclusive lower price bound in minor units, or empty
 * @param maxPriceMinor inclusive upper price bound in minor units, or empty
 */
public record ProductSearch(
    Optional<ProductStatus> status,
    Optional<String> skuPrefix,
    Optional<Long> minPriceMinor,
    Optional<Long> maxPriceMinor,
    SortField sortField,
    SortDirection direction,
    int page,
    int size) {

  private static final Pattern SKU_PREFIX = Pattern.compile("[A-Z0-9][A-Z0-9-]{0,39}");

  /** Columns a client may sort by. The SQL column is fixed in code, never taken from input. */
  public enum SortField {
    CREATED_AT("createdAt", "created_at"),
    NAME("name", "name"),
    PRICE("price", "price_minor"),
    SKU("sku", "sku");

    private final String apiName;
    private final String column;

    SortField(String apiName, String column) {
      this.apiName = apiName;
      this.column = column;
    }

    public String apiName() {
      return apiName;
    }

    public String column() {
      return column;
    }
  }

  public enum SortDirection {
    ASC,
    DESC
  }

  public ProductSearch {
    Objects.requireNonNull(status, "status");
    Objects.requireNonNull(skuPrefix, "skuPrefix");
    Objects.requireNonNull(minPriceMinor, "minPriceMinor");
    Objects.requireNonNull(maxPriceMinor, "maxPriceMinor");
    Objects.requireNonNull(sortField, "sortField");
    Objects.requireNonNull(direction, "direction");
  }

  /**
   * Builds a search from raw request parameters and enforces the configured bounds.
   *
   * @param sort {@code "field"} or {@code "field,asc|desc"}, e.g. {@code "price,desc"}; null means
   *     newest first
   * @throws InvalidQueryException if any parameter is outside its allowed range
   */
  public static ProductSearch fromRequest(
      ProductStatus status,
      String skuPrefix,
      Long minPriceMinor,
      Long maxPriceMinor,
      String sort,
      Integer page,
      Integer size,
      CatalogProperties limits) {

    int resolvedPage = page == null ? 0 : page;
    int resolvedSize = size == null ? limits.defaultPageSize() : size;
    if (resolvedPage < 0 || resolvedPage > limits.maxPageNumber()) {
      throw new InvalidQueryException("page", "must be between 0 and " + limits.maxPageNumber());
    }
    if (resolvedSize < 1 || resolvedSize > limits.maxPageSize()) {
      throw new InvalidQueryException("size", "must be between 1 and " + limits.maxPageSize());
    }

    Optional<String> prefix =
        Optional.ofNullable(skuPrefix).map(p -> p.trim().toUpperCase(Locale.ROOT));
    if (prefix.isPresent() && !SKU_PREFIX.matcher(prefix.get()).matches()) {
      throw new InvalidQueryException("skuPrefix", "must be 1-40 characters of A-Z, 0-9 or '-'");
    }
    if (minPriceMinor != null && minPriceMinor < 0) {
      throw new InvalidQueryException("minPrice", "must not be negative");
    }
    if (maxPriceMinor != null && maxPriceMinor < 0) {
      throw new InvalidQueryException("maxPrice", "must not be negative");
    }
    if (minPriceMinor != null && maxPriceMinor != null && minPriceMinor > maxPriceMinor) {
      throw new InvalidQueryException("minPrice", "must not exceed maxPrice");
    }

    SortField field = SortField.CREATED_AT;
    SortDirection direction = SortDirection.DESC;
    if (sort != null && !sort.isBlank()) {
      String[] parts = sort.split(",", -1);
      if (parts.length > 2) {
        throw new InvalidQueryException("sort", "must be 'field' or 'field,asc|desc'");
      }
      field = parseField(parts[0].trim());
      direction = parts.length == 2 ? parseDirection(parts[1].trim()) : SortDirection.ASC;
    }

    return new ProductSearch(
        Optional.ofNullable(status),
        prefix,
        Optional.ofNullable(minPriceMinor),
        Optional.ofNullable(maxPriceMinor),
        field,
        direction,
        resolvedPage,
        resolvedSize);
  }

  public long offset() {
    return (long) page * size;
  }

  private static SortField parseField(String apiName) {
    for (SortField candidate : SortField.values()) {
      if (candidate.apiName.equals(apiName)) {
        return candidate;
      }
    }
    throw new InvalidQueryException(
        "sort", "unsupported sort field; allowed: createdAt, name, price, sku");
  }

  private static SortDirection parseDirection(String raw) {
    return switch (raw.toLowerCase(Locale.ROOT)) {
      case "asc" -> SortDirection.ASC;
      case "desc" -> SortDirection.DESC;
      default -> throw new InvalidQueryException("sort", "direction must be asc or desc");
    };
  }
}
