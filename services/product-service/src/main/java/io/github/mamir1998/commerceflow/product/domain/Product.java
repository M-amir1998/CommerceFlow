package io.github.mamir1998.commerceflow.product.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * A catalog product. This class holds the business rules only; it knows nothing about HTTP, JSON or
 * the database, which keeps the rules easy to unit test.
 *
 * <p>Invariants:
 *
 * <ul>
 *   <li>The SKU never changes after creation (other services refer to it).
 *   <li>The price is always strictly positive. A zero price is rejected because the order service
 *       would otherwise create a payable order for nothing.
 *   <li>The name is non-blank and at most {@value #MAX_NAME_LENGTH} characters.
 * </ul>
 *
 * <p>{@code version} is the optimistic-locking version managed by persistence. The domain carries
 * it so that an API client can send it back ({@code If-Match}) and a lost update can be detected.
 * Orders snapshot the price and version at purchase time; later catalog changes never modify an
 * existing order.
 */
public final class Product {

  public static final int MAX_NAME_LENGTH = 200;

  private final UUID id;
  private final Sku sku;
  private String name;
  private Money price;
  private ProductStatus status;
  private final long version;
  private final Instant createdAt;
  private Instant updatedAt;

  private Product(
      UUID id,
      Sku sku,
      String name,
      Money price,
      ProductStatus status,
      long version,
      Instant createdAt,
      Instant updatedAt) {
    this.id = Objects.requireNonNull(id, "id");
    this.sku = Objects.requireNonNull(sku, "sku");
    this.name = validName(name);
    this.price = validPrice(price);
    this.status = Objects.requireNonNull(status, "status");
    this.version = version;
    this.createdAt = Objects.requireNonNull(createdAt, "createdAt");
    this.updatedAt = Objects.requireNonNull(updatedAt, "updatedAt");
  }

  /** Creates a new, active product. */
  public static Product create(UUID id, Sku sku, String name, Money price, Instant now) {
    return new Product(id, sku, name, price, ProductStatus.ACTIVE, 0, now, now);
  }

  /** Rebuilds a product from stored state. Validation still runs, so corrupt rows fail loudly. */
  public static Product restore(
      UUID id,
      Sku sku,
      String name,
      Money price,
      ProductStatus status,
      long version,
      Instant createdAt,
      Instant updatedAt) {
    return new Product(id, sku, name, price, status, version, createdAt, updatedAt);
  }

  public void rename(String newName, Instant now) {
    this.name = validName(newName);
    this.updatedAt = now;
  }

  public void changePrice(Money newPrice, Instant now) {
    this.price = validPrice(newPrice);
    this.updatedAt = now;
  }

  /**
   * Stops the product from being added to new orders. Orders that already captured a price snapshot
   * are not affected here; the order workflow decides what happens to them.
   *
   * @return {@code true} if the status changed, {@code false} if it was already inactive
   */
  public boolean deactivate(Instant now) {
    return transitionTo(ProductStatus.INACTIVE, now);
  }

  /**
   * @return {@code true} if the status changed, {@code false} if it was already active
   */
  public boolean activate(Instant now) {
    return transitionTo(ProductStatus.ACTIVE, now);
  }

  public boolean isPurchasable() {
    return status == ProductStatus.ACTIVE;
  }

  private boolean transitionTo(ProductStatus target, Instant now) {
    if (status == target) {
      return false;
    }
    status = target;
    updatedAt = now;
    return true;
  }

  private static String validName(String candidate) {
    Objects.requireNonNull(candidate, "name");
    String trimmed = candidate.strip();
    if (trimmed.isEmpty() || trimmed.length() > MAX_NAME_LENGTH) {
      throw new DomainValidationException(
          "Product name must be 1-" + MAX_NAME_LENGTH + " non-blank characters");
    }
    return trimmed;
  }

  private static Money validPrice(Money candidate) {
    Objects.requireNonNull(candidate, "price");
    if (!candidate.isPositive()) {
      throw new DomainValidationException("Product price must be positive, was " + candidate);
    }
    return candidate;
  }

  public UUID id() {
    return id;
  }

  public Sku sku() {
    return sku;
  }

  public String name() {
    return name;
  }

  public Money price() {
    return price;
  }

  public ProductStatus status() {
    return status;
  }

  public long version() {
    return version;
  }

  public Instant createdAt() {
    return createdAt;
  }

  public Instant updatedAt() {
    return updatedAt;
  }
}
