package io.github.mamir1998.commerceflow.product.application;

import java.util.UUID;

/**
 * The client's version (from {@code If-Match}) no longer matches the stored version: someone else
 * changed the product since the client read it. The client must re-read and decide again; the
 * server never silently overwrites the other change ("lost update").
 */
public class StaleVersionException extends CatalogException {

  private static final long serialVersionUID = 1L;

  public StaleVersionException(UUID id, long expectedVersion) {
    super(
        "STALE_VERSION",
        "Product " + id + " was modified concurrently; expected version " + expectedVersion);
  }
}
