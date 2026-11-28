package io.github.mamir1998.commerceflow.product.application;

import io.github.mamir1998.commerceflow.product.domain.Sku;

/** Another product already uses this SKU. Enforced by a unique constraint, also under races. */
public class DuplicateSkuException extends CatalogException {

  private static final long serialVersionUID = 1L;

  public DuplicateSkuException(Sku sku) {
    super("DUPLICATE_SKU", "A product with SKU " + sku + " already exists");
  }
}
