package io.github.mamir1998.commerceflow.contracts.events;

/**
 * A message that can never be processed, no matter how often it is retried: malformed JSON, an
 * unknown message type, an unsupported schema version, a missing required field, or a size above
 * the limit. Consumers must not retry these; they send them to the dead-letter topic with safe
 * diagnostics (milestone 6). The message text never quotes the payload.
 */
public class PoisonMessageException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  /** Machine-readable category, safe to log and to put in a dead-letter header. */
  public enum Reason {
    TOO_LARGE,
    MALFORMED,
    UNKNOWN_TYPE,
    UNSUPPORTED_VERSION,
    INVALID_PAYLOAD
  }

  private final Reason reason;

  public PoisonMessageException(Reason reason, String detail) {
    super(reason + ": " + detail);
    this.reason = reason;
  }

  public PoisonMessageException(Reason reason, String detail, Throwable cause) {
    super(reason + ": " + detail, cause);
    this.reason = reason;
  }

  public Reason reason() {
    return reason;
  }
}
