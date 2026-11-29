package io.github.mamir1998.commerceflow.contracts.events;

import java.util.List;
import java.util.Objects;

/** Small argument checks used by payload records (kept here to avoid a utility dependency). */
final class Require {

  private Require() {}

  static <T> T present(T value, String name) {
    return Objects.requireNonNull(value, name + " is required");
  }

  static String text(String value, String name) {
    present(value, name);
    if (value.isBlank() || value.length() > 200) {
      throw new IllegalArgumentException(name + " must be 1-200 characters");
    }
    return value;
  }

  static long positive(long value, String name) {
    if (value <= 0) {
      throw new IllegalArgumentException(name + " must be positive");
    }
    return value;
  }

  static String isoCurrency(String value) {
    present(value, "currency");
    if (!value.matches("[A-Z]{3}")) {
      throw new IllegalArgumentException("currency must be an ISO-4217 code");
    }
    return value;
  }

  static <T> List<T> nonEmpty(List<T> value, String name) {
    present(value, name);
    if (value.isEmpty() || value.size() > 50) {
      throw new IllegalArgumentException(name + " must have 1-50 entries");
    }
    return List.copyOf(value);
  }
}
