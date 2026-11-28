package io.github.mamir1998.commerceflow.product.application;

/** A list-query parameter is outside its allowed range or not in an allowlist. */
public class InvalidQueryException extends CatalogException {

  private static final long serialVersionUID = 1L;

  private final String parameter;

  public InvalidQueryException(String parameter, String problem) {
    super("INVALID_QUERY", "Query parameter '" + parameter + "' " + problem);
    this.parameter = parameter;
  }

  public String parameter() {
    return parameter;
  }
}
