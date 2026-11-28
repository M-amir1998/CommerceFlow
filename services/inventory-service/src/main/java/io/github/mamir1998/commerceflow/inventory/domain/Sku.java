package io.github.mamir1998.commerceflow.inventory.domain;

import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Stock keeping unit: the business identifier of a sellable item, shared by the catalog, order and
 * inventory services. The canonical form is upper case, 3-40 characters of {@code A-Z}, {@code 0-9}
 * and {@code -}, starting with a letter or digit. Keeping one canonical spelling means "abc-1" and
 * "ABC-1" can never become two different products or two different stock rows.
 *
 * @param value canonical SKU text
 */
public record Sku(String value) {

  private static final Pattern CANONICAL = Pattern.compile("[A-Z0-9][A-Z0-9-]{2,39}");

  public Sku {
    Objects.requireNonNull(value, "value");
    if (!CANONICAL.matcher(value).matches()) {
      throw new DomainValidationException(
          "SKU must be 3-40 characters of A-Z, 0-9 or '-', starting with a letter or digit");
    }
  }

  /** Normalizes user input (trims, upper-cases) and validates it. */
  public static Sku of(String raw) {
    Objects.requireNonNull(raw, "raw");
    return new Sku(raw.trim().toUpperCase(Locale.ROOT));
  }

  @Override
  public String toString() {
    return value;
  }
}
