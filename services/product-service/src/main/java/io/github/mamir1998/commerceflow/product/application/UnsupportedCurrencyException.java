package io.github.mamir1998.commerceflow.product.application;

/** The MVP accepts exactly one configured currency. */
public class UnsupportedCurrencyException extends CatalogException {

  private static final long serialVersionUID = 1L;

  public UnsupportedCurrencyException(String requested, String supported) {
    super(
        "CURRENCY_NOT_SUPPORTED",
        "Currency " + requested + " is not supported; this catalog uses " + supported);
  }
}
