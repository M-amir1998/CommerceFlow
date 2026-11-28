package io.github.mamir1998.commerceflow.product.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.Currency;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class MoneyTest {

  @ParameterizedTest
  @CsvSource({
    "12.50, EUR, 1250",
    "12.5, EUR, 1250",
    "0.01, EUR, 1",
    "100, JPY, 100",
    "7, EUR, 700"
  })
  void parsesDecimalStringsIntoMinorUnits(String decimal, String currency, long expectedMinor) {
    assertThat(Money.parse(decimal, currency).minorUnits()).isEqualTo(expectedMinor);
  }

  @Test
  void rejectsMoreFractionDigitsThanTheCurrencyAllowsInsteadOfRounding() {
    assertThatThrownBy(() -> Money.parse("12.345", "EUR"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("fraction digits");
    assertThatThrownBy(() -> Money.parse("1.5", "JPY"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void acceptsTrailingZerosBeyondTheCurrencyScale() {
    assertThat(Money.parse("12.5000", "EUR")).isEqualTo(Money.ofMinor(1250, "EUR"));
  }

  @Test
  void rejectsAmountsThatDoNotFitInALong() {
    assertThatThrownBy(() -> Money.parse("999999999999999999999", "EUR"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("out of range");
  }

  @Test
  void rejectsCurrenciesWithoutAMinorUnit() {
    // XXX is the ISO code for "no currency" and has no defined fraction digits.
    assertThatThrownBy(() -> Money.zero(Currency.getInstance("XXX")))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void arithmeticKeepsCurrencyAndIsExact() {
    Money price = Money.ofMinor(1999, "EUR");

    assertThat(price.times(3)).isEqualTo(Money.ofMinor(5997, "EUR"));
    assertThat(price.plus(Money.ofMinor(1, "EUR"))).isEqualTo(Money.ofMinor(2000, "EUR"));
    assertThat(price.minus(price).isZero()).isTrue();
  }

  @Test
  void refusesToMixCurrencies() {
    assertThatThrownBy(() -> Money.ofMinor(100, "EUR").plus(Money.ofMinor(100, "USD")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Currency mismatch");
  }

  @Test
  void overflowFailsInsteadOfWrappingToANegativeAmount() {
    Money huge = Money.ofMinor(Long.MAX_VALUE / 2 + 1, "EUR");

    assertThatThrownBy(() -> huge.times(2)).isInstanceOf(ArithmeticException.class);
    assertThatThrownBy(() -> huge.plus(huge)).isInstanceOf(ArithmeticException.class);
  }

  @Test
  void convertsToDecimalWithCurrencyScaleAndFormatsReadably() {
    Money money = Money.ofMinor(1250, "EUR");

    assertThat(money.toDecimal()).isEqualByComparingTo(new BigDecimal("12.50"));
    assertThat(money.toDecimal().scale()).isEqualTo(2);
    assertThat(money).hasToString("EUR 12.50");
  }

  @Test
  void signPredicates() {
    assertThat(Money.ofMinor(1, "EUR").isPositive()).isTrue();
    assertThat(Money.ofMinor(-1, "EUR").isNegative()).isTrue();
    assertThat(Money.ofMinor(0, "EUR").isPositive()).isFalse();
  }
}
