# ADR 0003: Money as integer minor units with an explicit currency

- Status: accepted
- Date: 2026-11-28

## Context

Prices, order totals, authorizations, captures and refunds must add up exactly. Floating point
cannot represent most decimal amounts. `BigDecimal` is exact, but it needs consistent scale and
rounding everywhere, and `equals` treats `1.0` and `1.00` as different values.

## Decision

`Money(long minorUnits, Currency currency)`. For example, EUR 12.50 is stored as `1250`.

- Parsing rejects amounts with more fraction digits than the currency allows. It never rounds
  silently.
- `plus`, `minus` and `times(quantity)` use `Math.*Exact`, so overflow throws instead of wrapping.
- Mixed-currency arithmetic throws. The MVP supports one configured currency and rejects
  mixed-currency orders. There is no FX.
- Databases store `BIGINT` minor units plus a `CHAR(3)` currency code. Events carry
  `{"amountMinor": 1250, "currency": "EUR"}`.
- Product prices must be strictly positive. The brief mentions both "non-negative" and
  "positive". Positive was chosen because a zero-price product would create payable orders for
  nothing.

## Consequences

- Equality is exact and simple (record equality).
- A `long` holds about 9.2e16 cents, far beyond any realistic order. Overflow is still detected.
- Conversion to decimal happens only at the API edge (`toDecimal()`).
