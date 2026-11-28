package io.github.mamir1998.commerceflow.product.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SkuTest {

  @Test
  void normalizesUserInputToOneCanonicalSpelling() {
    assertThat(Sku.of("  mug-blue-01 ")).isEqualTo(new Sku("MUG-BLUE-01"));
    assertThat(Sku.of("mug-blue-01")).isEqualTo(Sku.of("MUG-BLUE-01"));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "AB",
        "-ABC",
        "ABC_1",
        "ABC 1",
        "ÄBC",
        "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789ABCDE"
      })
  void rejectsNonCanonicalValues(String raw) {
    assertThatThrownBy(() -> Sku.of(raw)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void constructorDoesNotNormalizeSoStoredValuesMustAlreadyBeCanonical() {
    assertThatThrownBy(() -> new Sku("abc-1")).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void acceptsBoundaryLengths() {
    assertThat(Sku.of("ABC").value()).hasSize(3);
    assertThat(Sku.of("A".repeat(40)).value()).hasSize(40);
  }
}
