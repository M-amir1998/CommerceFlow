package io.github.mamir1998.commerceflow.product.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ProductTest {

  private static final Instant T0 = Instant.parse("2026-01-01T10:00:00Z");
  private static final Instant T1 = Instant.parse("2026-01-01T11:00:00Z");
  private static final UUID ID = UUID.fromString("00000000-0000-0000-0000-000000000001");

  private static Product mug() {
    return Product.create(ID, Sku.of("MUG-01"), "Blue mug", Money.ofMinor(1299, "EUR"), T0);
  }

  @Test
  void newProductsAreActiveAndPurchasable() {
    Product product = mug();

    assertThat(product.status()).isEqualTo(ProductStatus.ACTIVE);
    assertThat(product.isPurchasable()).isTrue();
    assertThat(product.version()).isZero();
    assertThat(product.createdAt()).isEqualTo(T0);
    assertThat(product.updatedAt()).isEqualTo(T0);
  }

  @Test
  void rejectsZeroAndNegativePrices() {
    assertThatThrownBy(
            () -> Product.create(ID, Sku.of("MUG-01"), "Mug", Money.ofMinor(0, "EUR"), T0))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("positive");
    Product product = mug();
    assertThatThrownBy(() -> product.changePrice(Money.ofMinor(-1, "EUR"), T1))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(product.price()).isEqualTo(Money.ofMinor(1299, "EUR"));
  }

  @Test
  void trimsNamesAndRejectsBlankOrOverlongOnes() {
    Product product = mug();
    product.rename("  Red mug  ", T1);
    assertThat(product.name()).isEqualTo("Red mug");
    assertThat(product.updatedAt()).isEqualTo(T1);

    assertThatThrownBy(() -> product.rename("   ", T1))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> product.rename("x".repeat(Product.MAX_NAME_LENGTH + 1), T1))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(product.name()).isEqualTo("Red mug");
  }

  @Test
  void priceChangeUpdatesTimestamp() {
    Product product = mug();
    product.changePrice(Money.ofMinor(1499, "EUR"), T1);

    assertThat(product.price()).isEqualTo(Money.ofMinor(1499, "EUR"));
    assertThat(product.updatedAt()).isEqualTo(T1);
  }

  @Test
  void deactivationIsIdempotentAndReportsWhetherAnythingChanged() {
    Product product = mug();

    assertThat(product.deactivate(T1)).isTrue();
    assertThat(product.isPurchasable()).isFalse();
    assertThat(product.deactivate(T1.plusSeconds(60))).isFalse();
    assertThat(product.updatedAt()).isEqualTo(T1);

    assertThat(product.activate(T1.plusSeconds(120))).isTrue();
    assertThat(product.isPurchasable()).isTrue();
  }

  @Test
  void restoreValidatesStoredState() {
    assertThatThrownBy(
            () ->
                Product.restore(
                    ID,
                    Sku.of("MUG-01"),
                    "",
                    Money.ofMinor(100, "EUR"),
                    ProductStatus.ACTIVE,
                    3,
                    T0,
                    T0))
        .isInstanceOf(IllegalArgumentException.class);

    Product restored =
        Product.restore(
            ID,
            Sku.of("MUG-01"),
            "Mug",
            Money.ofMinor(100, "EUR"),
            ProductStatus.INACTIVE,
            3,
            T0,
            T1);
    assertThat(restored.version()).isEqualTo(3);
    assertThat(restored.isPurchasable()).isFalse();
  }
}
