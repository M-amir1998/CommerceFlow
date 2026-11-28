package io.github.mamir1998.commerceflow.product.domain;

import java.math.BigDecimal;
import java.util.Currency;
import java.util.Objects;

/**
 * An amount of money in one currency, stored as an integer count of the currency's minor unit (for
 * EUR: cents). Integer arithmetic avoids floating-point rounding errors entirely, and every
 * operation that could overflow uses {@link Math} exact methods so that an overflow fails loudly
 * instead of wrapping around to a negative price.
 *
 * <p>Parsing never rounds silently: {@code "12.345"} in EUR is rejected rather than turned into
 * {@code 12.34} or {@code 12.35}.
 *
 * @param minorUnits amount in the currency's minor unit; may be negative (e.g. refunds)
 * @param currency ISO-4217 currency with a defined number of fraction digits
 */
public record Money(long minorUnits, Currency currency) {

  public Money {
    Objects.requireNonNull(currency, "currency");
    if (currency.getDefaultFractionDigits() < 0) {
      throw new DomainValidationException(
          "Currency " + currency.getCurrencyCode() + " has no defined minor unit");
    }
  }

  /** Creates money from a minor-unit amount, e.g. {@code ofMinor(1250, "EUR")} is EUR 12.50. */
  public static Money ofMinor(long minorUnits, String currencyCode) {
    return new Money(minorUnits, Currency.getInstance(currencyCode));
  }

  /**
   * Parses a decimal string such as {@code "12.50"}.
   *
   * @throws DomainValidationException if the value is not a number, has more fraction digits than
   *     the currency allows or does not fit in a {@code long} number of minor units
   */
  public static Money parse(String decimalAmount, String currencyCode) {
    Objects.requireNonNull(decimalAmount, "decimalAmount");
    Currency currency = Currency.getInstance(currencyCode);
    BigDecimal value;
    try {
      value = new BigDecimal(decimalAmount.trim());
    } catch (NumberFormatException e) {
      throw new DomainValidationException("Amount is not a decimal number", e);
    }
    int digits = currency.getDefaultFractionDigits();
    if (value.stripTrailingZeros().scale() > digits) {
      throw new DomainValidationException(
          "Amount " + decimalAmount + " has more than " + digits + " fraction digits");
    }
    try {
      return new Money(value.movePointRight(digits).longValueExact(), currency);
    } catch (ArithmeticException e) {
      throw new DomainValidationException("Amount " + decimalAmount + " is out of range", e);
    }
  }

  public static Money zero(Currency currency) {
    return new Money(0, currency);
  }

  public Money plus(Money other) {
    requireSameCurrency(other);
    return new Money(Math.addExact(minorUnits, other.minorUnits), currency);
  }

  public Money minus(Money other) {
    requireSameCurrency(other);
    return new Money(Math.subtractExact(minorUnits, other.minorUnits), currency);
  }

  /** Multiplies by a line quantity. Throws {@link ArithmeticException} on overflow. */
  public Money times(int quantity) {
    return new Money(Math.multiplyExact(minorUnits, (long) quantity), currency);
  }

  public boolean isPositive() {
    return minorUnits > 0;
  }

  public boolean isNegative() {
    return minorUnits < 0;
  }

  public boolean isZero() {
    return minorUnits == 0;
  }

  public boolean isSameCurrency(Money other) {
    return currency.equals(other.currency);
  }

  /** The amount as a decimal with the currency's scale, e.g. {@code 12.50}. */
  public BigDecimal toDecimal() {
    return BigDecimal.valueOf(minorUnits, currency.getDefaultFractionDigits());
  }

  private void requireSameCurrency(Money other) {
    Objects.requireNonNull(other, "other");
    if (!isSameCurrency(other)) {
      throw new DomainValidationException(
          "Currency mismatch: "
              + currency.getCurrencyCode()
              + " vs "
              + other.currency.getCurrencyCode());
    }
  }

  @Override
  public String toString() {
    return currency.getCurrencyCode() + " " + toDecimal().toPlainString();
  }
}
