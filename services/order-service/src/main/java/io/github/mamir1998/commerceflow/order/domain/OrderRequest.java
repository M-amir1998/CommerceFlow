package io.github.mamir1998.commerceflow.order.domain;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * What a customer asked for, in canonical form: SKUs normalized and sorted, duplicates merged. Two
 * requests that mean the same thing ({@code [mug x1, mug x1]} and {@code [MUG x2]}) have the same
 * canonical form and therefore the same {@link #fingerprint()}, which is what the idempotency check
 * compares.
 *
 * <p>The fingerprint covers only what the client controls (items and quantities). Prices are not
 * part of it: a replay returns the order with the prices frozen the first time.
 */
public record OrderRequest(List<Item> items) {

  public static final int MAX_LINES = 50;

  /** One requested SKU and quantity. */
  public record Item(Sku sku, int quantity) {
    public Item {
      Objects.requireNonNull(sku, "sku");
      if (quantity < 1 || quantity > OrderLine.MAX_QUANTITY) {
        throw new DomainValidationException(
            "Quantity for " + sku + " must be between 1 and " + OrderLine.MAX_QUANTITY);
      }
    }
  }

  public OrderRequest {
    items = List.copyOf(items);
    if (items.isEmpty() || items.size() > MAX_LINES) {
      throw new DomainValidationException("An order needs 1 to " + MAX_LINES + " distinct SKUs");
    }
  }

  public static OrderRequest normalize(List<Item> raw) {
    Map<String, Integer> merged = new TreeMap<>();
    for (Item item : raw) {
      merged.merge(item.sku().value(), item.quantity(), Math::addExact);
    }
    return new OrderRequest(
        merged.entrySet().stream().map(e -> new Item(new Sku(e.getKey()), e.getValue())).toList());
  }

  /** Versioned, unambiguous text form, e.g. {@code v1|LAMP-1:1|MUG-1:2}. */
  public String canonicalForm() {
    StringBuilder sb = new StringBuilder("v1");
    for (Item item : items) {
      sb.append('|').append(item.sku().value()).append(':').append(item.quantity());
    }
    return sb.toString();
  }

  /** SHA-256 (hex) of the canonical form. */
  public String fingerprint() {
    return sha256Hex(canonicalForm());
  }

  public List<Sku> skus() {
    return items.stream().map(Item::sku).toList();
  }

  public static String sha256Hex(String text) {
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is required by every Java platform", e);
    }
  }
}
