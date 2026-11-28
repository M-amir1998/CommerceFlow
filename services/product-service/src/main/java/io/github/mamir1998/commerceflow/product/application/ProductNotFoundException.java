package io.github.mamir1998.commerceflow.product.application;

/** No product exists with the requested id or SKU. */
public class ProductNotFoundException extends CatalogException {

  private static final long serialVersionUID = 1L;

  public ProductNotFoundException(String reference) {
    super("PRODUCT_NOT_FOUND", "No product found for " + reference);
  }
}
