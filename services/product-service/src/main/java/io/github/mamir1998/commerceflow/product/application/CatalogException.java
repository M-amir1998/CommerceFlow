package io.github.mamir1998.commerceflow.product.application;

/**
 * Base class for expected, client-facing catalog failures. Each subclass carries a stable error
 * code that API clients can rely on; the web adapter maps it to an HTTP status and an RFC 9457
 * problem response.
 */
public abstract class CatalogException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  private final String code;

  protected CatalogException(String code, String message) {
    super(message);
    this.code = code;
  }

  /** Stable, machine-readable error code such as {@code PRODUCT_NOT_FOUND}. */
  public String code() {
    return code;
  }
}
