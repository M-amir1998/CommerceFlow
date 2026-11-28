package io.github.mamir1998.commerceflow.product.application;

/** Input records for catalog use cases. Money is passed as minor units plus currency code. */
public final class ProductCommands {

  private ProductCommands() {}

  public record CreateProduct(String sku, String name, long priceMinor, String currency) {}

  /** Full replacement of the mutable fields (HTTP PUT semantics). The SKU is immutable. */
  public record UpdateProduct(String name, long priceMinor, String currency) {}
}
