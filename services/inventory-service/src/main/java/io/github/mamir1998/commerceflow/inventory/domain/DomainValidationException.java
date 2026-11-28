package io.github.mamir1998.commerceflow.inventory.domain;

/**
 * A business rule rejected a value. The message is written by this codebase for API clients, so it
 * is safe to return in an error response. This is unlike arbitrary {@link
 * IllegalArgumentException}s from libraries, whose messages may leak internals.
 */
public class DomainValidationException extends IllegalArgumentException {

  private static final long serialVersionUID = 1L;

  public DomainValidationException(String message) {
    super(message);
  }

  public DomainValidationException(String message, Throwable cause) {
    super(message, cause);
  }
}
