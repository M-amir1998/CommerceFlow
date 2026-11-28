package io.github.mamir1998.commerceflow.product.domain;

/** Lifecycle of a catalog product. Only {@link #ACTIVE} products can be added to new orders. */
public enum ProductStatus {
  ACTIVE,
  INACTIVE
}
