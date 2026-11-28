package io.github.mamir1998.commerceflow.product.adapter.out.persistence;

import io.github.mamir1998.commerceflow.product.domain.ProductStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.UUID;

/**
 * JPA mapping of the {@code product} table. Deliberately separate from the domain {@code Product}:
 * JPA needs a no-arg constructor and mutable fields, which would weaken the domain's invariants.
 * Mapping happens in {@link PostgresProductStore}.
 */
@Entity
@Table(name = "product")
class ProductEntity {

  @Id private UUID id;

  @Column(nullable = false, updatable = false, length = 40)
  private String sku;

  @Column(nullable = false, length = 200)
  private String name;

  @Column(name = "price_minor", nullable = false)
  private long priceMinor;

  @Column(nullable = false, length = 3)
  private String currency;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false, length = 16)
  private ProductStatus status;

  /**
   * Hibernate adds {@code WHERE version = ?} to every UPDATE and increments the value. If no row
   * matches, someone else updated it first and Hibernate throws an optimistic-lock exception. A
   * {@code null} version marks a new entity, so {@code save} uses INSERT rather than MERGE.
   */
  @Version private Long version;

  @Column(name = "created_at", nullable = false, updatable = false)
  private Instant createdAt;

  @Column(name = "updated_at", nullable = false)
  private Instant updatedAt;

  protected ProductEntity() {
    // for JPA
  }

  ProductEntity(
      UUID id,
      String sku,
      String name,
      long priceMinor,
      String currency,
      ProductStatus status,
      Instant createdAt,
      Instant updatedAt) {
    this.id = id;
    this.sku = sku;
    this.name = name;
    this.priceMinor = priceMinor;
    this.currency = currency;
    this.status = status;
    this.createdAt = createdAt;
    this.updatedAt = updatedAt;
  }

  void applyChanges(
      String newName, long newPriceMinor, String newCurrency, ProductStatus newStatus, Instant at) {
    this.name = newName;
    this.priceMinor = newPriceMinor;
    this.currency = newCurrency;
    this.status = newStatus;
    this.updatedAt = at;
  }

  UUID getId() {
    return id;
  }

  String getSku() {
    return sku;
  }

  String getName() {
    return name;
  }

  long getPriceMinor() {
    return priceMinor;
  }

  String getCurrency() {
    return currency;
  }

  ProductStatus getStatus() {
    return status;
  }

  Long getVersion() {
    return version;
  }

  Instant getCreatedAt() {
    return createdAt;
  }

  Instant getUpdatedAt() {
    return updatedAt;
  }
}
