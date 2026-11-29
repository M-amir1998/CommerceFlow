package io.github.mamir1998.commerceflow.order.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.mamir1998.commerceflow.order.application.OrderCursor;
import io.github.mamir1998.commerceflow.order.application.OrderExceptions.InvalidCursorException;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

class OrderDomainTest {

  private static final Instant NOW = Instant.parse("2026-07-01T09:00:00Z");
  private static final UUID ID = UUID.fromString("00000000-0000-0000-0000-000000000042");

  private static OrderLine line(String sku, int qty, long unitMinor) {
    return new OrderLine(Sku.of(sku), qty, Money.ofMinor(unitMinor, "EUR"), 3);
  }

  @Test
  void totalIsComputedFromFrozenLinePrices() {
    Order order =
        Order.place(ID, "cust-1", List.of(line("MUG-1", 2, 1299), line("LAMP-1", 1, 3999)), NOW);

    assertThat(order.total()).isEqualTo(Money.ofMinor(2 * 1299 + 3999, "EUR"));
    assertThat(order.state()).isEqualTo(OrderState.PENDING);
    assertThat(order.isOwnedBy("cust-1")).isTrue();
    assertThat(order.isOwnedBy("cust-2")).isFalse();
  }

  @Test
  void rejectsMixedCurrenciesEmptyOrdersAndDuplicateSkus() {
    OrderLine usd = new OrderLine(Sku.of("CAP-1"), 1, Money.ofMinor(500, "USD"), 1);
    assertThatThrownBy(() -> Order.place(ID, "c", List.of(line("MUG-1", 1, 100), usd), NOW))
        .isInstanceOf(DomainValidationException.class)
        .hasMessageContaining("Mixed-currency");
    assertThatThrownBy(() -> Order.place(ID, "c", List.of(), NOW))
        .isInstanceOf(DomainValidationException.class);
    assertThatThrownBy(
            () -> Order.place(ID, "c", List.of(line("MUG-1", 1, 100), line("MUG-1", 2, 100)), NOW))
        .isInstanceOf(DomainValidationException.class);
  }

  @Test
  void storedTotalMustMatchLines() {
    assertThatThrownBy(
            () ->
                new Order(
                    ID,
                    "c",
                    OrderState.PENDING,
                    List.of(line("MUG-1", 1, 100)),
                    Money.ofMinor(99, "EUR"),
                    0,
                    NOW,
                    NOW))
        .isInstanceOf(IllegalStateException.class);
  }

  @ParameterizedTest(name = "{0} -> {1} allowed={2}")
  @CsvSource({
    "PENDING, RESERVING, true",
    "RESERVING, AUTHORIZING, true",
    "RESERVING, FAILED, true",
    "RESERVING, COMPENSATING, true",
    "AUTHORIZING, COMMITTING_STOCK, true",
    "AUTHORIZING, COMPENSATING, true",
    "COMMITTING_STOCK, CAPTURING, true",
    "CAPTURING, CONFIRMED, true",
    "CAPTURING, MANUAL_REVIEW, true",
    "COMPENSATING, FAILED, true",
    "MANUAL_REVIEW, CONFIRMED, true",
    "PENDING, CONFIRMED, false",
    "AUTHORIZING, CONFIRMED, false",
    "AUTHORIZING, FAILED, false",
    "CAPTURING, RESERVING, false",
    "CONFIRMED, COMPENSATING, false",
    "FAILED, RESERVING, false",
    "CANCELLED, PENDING, false"
  })
  void transitionTable(OrderState from, OrderState to, boolean allowed) {
    assertThat(from.canTransitionTo(to)).isEqualTo(allowed);
  }

  @ParameterizedTest
  @EnumSource(
      value = OrderState.class,
      names = {"CONFIRMED", "FAILED", "CANCELLED"})
  void terminalStatesAllowNothing(OrderState terminal) {
    assertThat(terminal.isTerminal()).isTrue();
    for (OrderState target : OrderState.values()) {
      assertThat(terminal.canTransitionTo(target)).isFalse();
    }
  }

  @Test
  void failureAfterAPaymentStepMustGoThroughCompensation() {
    // Once payment may have been authorized, the order can only fail via COMPENSATING, so an
    // authorization is never left dangling behind a FAILED order.
    for (OrderState s :
        EnumSet.of(OrderState.AUTHORIZING, OrderState.COMMITTING_STOCK, OrderState.CAPTURING)) {
      assertThat(s.canTransitionTo(OrderState.FAILED)).as(s.name()).isFalse();
      assertThat(s.canTransitionTo(OrderState.COMPENSATING)).as(s.name()).isTrue();
    }
  }

  @Test
  void illegalTransitionThrowsAndLegalOneBumpsVersion() {
    Order order = Order.place(ID, "c", List.of(line("MUG-1", 1, 100)), NOW);
    assertThatThrownBy(() -> order.transitionTo(OrderState.CONFIRMED, NOW))
        .isInstanceOf(IllegalStateException.class);
    Order next = order.transitionTo(OrderState.RESERVING, NOW.plusSeconds(1));
    assertThat(next.version()).isEqualTo(1);
    assertThat(next.updatedAt()).isEqualTo(NOW.plusSeconds(1));
  }

  @Test
  void equivalentRequestsHaveTheSameFingerprint() {
    OrderRequest a =
        OrderRequest.normalize(
            List.of(
                new OrderRequest.Item(Sku.of("mug-1"), 1),
                new OrderRequest.Item(Sku.of("LAMP-1"), 1),
                new OrderRequest.Item(Sku.of("MUG-1"), 1)));
    OrderRequest b =
        OrderRequest.normalize(
            List.of(
                new OrderRequest.Item(Sku.of("LAMP-1"), 1),
                new OrderRequest.Item(Sku.of("MUG-1"), 2)));
    OrderRequest c = OrderRequest.normalize(List.of(new OrderRequest.Item(Sku.of("MUG-1"), 2)));

    assertThat(a.canonicalForm()).isEqualTo("v1|LAMP-1:1|MUG-1:2");
    assertThat(a.fingerprint()).isEqualTo(b.fingerprint()).hasSize(64);
    assertThat(c.fingerprint()).isNotEqualTo(a.fingerprint());
  }

  @Test
  void idempotencyKeyIsValidatedAndNeverPrinted() {
    IdempotencyKey key = new IdempotencyKey("checkout-7f3a9c21");
    assertThat(key.toString())
        .doesNotContain("checkout-7f3a9c21")
        .startsWith("IdempotencyKey[sha256=");
    assertThat(key.hash()).hasSize(64).isEqualTo(new IdempotencyKey("checkout-7f3a9c21").hash());
    assertThatThrownBy(() -> new IdempotencyKey("short"))
        .isInstanceOf(DomainValidationException.class);
    assertThatThrownBy(() -> new IdempotencyKey("has space 12345"))
        .isInstanceOf(DomainValidationException.class);
  }

  @Test
  void cursorRoundTripsAndRejectsGarbage() {
    OrderCursor cursor = new OrderCursor(Instant.parse("2026-07-01T09:00:00.123456Z"), ID);
    assertThat(OrderCursor.decode(cursor.encode())).isEqualTo(cursor);
    assertThatThrownBy(() -> OrderCursor.decode("not!base64"))
        .isInstanceOf(InvalidCursorException.class);
    assertThatThrownBy(() -> OrderCursor.decode("Zm9v")).isInstanceOf(InvalidCursorException.class);
  }
}
