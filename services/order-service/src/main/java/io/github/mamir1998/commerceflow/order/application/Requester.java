package io.github.mamir1998.commerceflow.order.application;

import java.util.Objects;

/**
 * The authenticated caller, derived from a validated JWT by the web adapter (never from a header or
 * request body the client controls).
 *
 * @param subject the OIDC subject ({@code sub}); identifies the customer
 * @param operationsAdmin true if the caller has the {@code operations-admin} role and may read any
 *     customer's orders (each such access is logged)
 */
public record Requester(String subject, boolean operationsAdmin) {

  public Requester {
    Objects.requireNonNull(subject, "subject");
    if (subject.isBlank() || subject.length() > 255) {
      throw new IllegalArgumentException("subject must be 1-255 characters");
    }
  }
}
