package io.github.mamir1998.commerceflow.notification.domain;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Synthetic recipients. The platform stores no real contact data: a customer's address is a
 * non-reversible {@code example.invalid} alias of the opaque customer reference (the token
 * subject), and the {@code .invalid} TLD can never be delivered.
 */
public final class Recipients {

  private Recipients() {}

  public static String forCustomer(String customerRef) {
    if (customerRef == null || customerRef.isBlank()) {
      throw new IllegalArgumentException("customerRef is required");
    }
    try {
      byte[] hash =
          MessageDigest.getInstance("SHA-256").digest(customerRef.getBytes(StandardCharsets.UTF_8));
      return "customer-" + HexFormat.of().formatHex(hash).substring(0, 12) + "@example.invalid";
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is required by the Java platform", e);
    }
  }
}
