package io.github.mamir1998.commerceflow.order.domain;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Client-chosen key that makes order creation safe to retry: the same customer sending the same key
 * gets the same order back instead of a second order. Only its {@link #hash()} is stored or logged.
 *
 * @param value 8-100 characters of {@code A-Z a-z 0-9 - _}, e.g. a UUID
 */
public record IdempotencyKey(String value) {

  private static final Pattern FORMAT = Pattern.compile("[A-Za-z0-9_-]{8,100}");

  public IdempotencyKey {
    Objects.requireNonNull(value, "value");
    if (!FORMAT.matcher(value).matches()) {
      throw new DomainValidationException(
          "Idempotency-Key must be 8-100 characters of A-Z, a-z, 0-9, '-' or '_'");
    }
  }

  public String hash() {
    return OrderRequest.sha256Hex(value);
  }

  /** Never print the key itself. */
  @Override
  public String toString() {
    return "IdempotencyKey[sha256=" + hash().substring(0, 12) + "...]";
  }
}
