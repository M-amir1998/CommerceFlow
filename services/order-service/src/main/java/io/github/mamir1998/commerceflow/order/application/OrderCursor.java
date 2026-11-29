package io.github.mamir1998.commerceflow.order.application;

import io.github.mamir1998.commerceflow.order.application.OrderExceptions.InvalidCursorException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

/**
 * Position in a customer's order history for keyset pagination: "orders older than (createdAt,
 * id)". Unlike OFFSET, the cost of a page does not grow with its depth, and rows inserted meanwhile
 * do not shift pages. Encoded as opaque base64url text so clients treat it as a token.
 */
public record OrderCursor(Instant createdAt, UUID id) {

  public String encode() {
    String raw = createdAt.getEpochSecond() + "." + createdAt.getNano() + "." + id;
    return Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(raw.getBytes(StandardCharsets.UTF_8));
  }

  public static OrderCursor decode(String token) {
    try {
      String raw = new String(Base64.getUrlDecoder().decode(token), StandardCharsets.UTF_8);
      String[] parts = raw.split("\\.", 3);
      if (parts.length != 3) {
        throw new InvalidCursorException();
      }
      Instant at = Instant.ofEpochSecond(Long.parseLong(parts[0]), Long.parseLong(parts[1]));
      return new OrderCursor(at, UUID.fromString(parts[2]));
    } catch (IllegalArgumentException | java.time.DateTimeException e) {
      throw new InvalidCursorException();
    }
  }
}
