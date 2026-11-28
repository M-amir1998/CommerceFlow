package io.github.mamir1998.commerceflow.product.adapter.in.web;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Converts between the optimistic-locking version and HTTP entity tags. A product at version 3 has
 * {@code ETag: "3"}; a client updates it with {@code If-Match: "3"}.
 */
final class ETags {

  private static final Pattern STRONG_NUMERIC_TAG = Pattern.compile("\"(\\d{1,18})\"");

  private ETags() {}

  static String of(long version) {
    return "\"" + version + "\"";
  }

  /**
   * Parses an {@code If-Match} header.
   *
   * @throws PreconditionRequiredException if the header is missing
   * @throws InvalidIfMatchException if it is not a single strong numeric tag
   */
  static long parseIfMatch(String header) {
    if (header == null || header.isBlank()) {
      throw new PreconditionRequiredException();
    }
    Matcher matcher = STRONG_NUMERIC_TAG.matcher(header.trim());
    if (!matcher.matches()) {
      throw new InvalidIfMatchException();
    }
    return Long.parseLong(matcher.group(1));
  }

  /** Thrown when a modifying request omits {@code If-Match}; mapped to HTTP 428. */
  static final class PreconditionRequiredException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    PreconditionRequiredException() {
      super("If-Match header with the product's current ETag is required");
    }
  }

  /** Thrown for a malformed {@code If-Match}; mapped to HTTP 400. */
  static final class InvalidIfMatchException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    InvalidIfMatchException() {
      super("If-Match must be a single strong ETag such as \"3\"");
    }
  }
}
