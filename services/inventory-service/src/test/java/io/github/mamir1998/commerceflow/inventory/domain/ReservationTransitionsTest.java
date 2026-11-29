package io.github.mamir1998.commerceflow.inventory.domain;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.mamir1998.commerceflow.inventory.domain.ReservationTransitions.Action;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Every cell of the transition table, including the forbidden ones. */
class ReservationTransitionsTest {

  @ParameterizedTest(name = "commit from {0} (deadline passed: {1}) -> {2}")
  @CsvSource({
    "RESERVED, false, APPLY",
    "RESERVED, true, EXPIRE",
    "COMMITTED, false, NO_OP",
    "COMMITTED, true, NO_OP",
    "EXPIRED, true, NO_OP",
    "RELEASED, false, REFUSE",
    "REJECTED, false, REFUSE",
    "REVERSED, false, REFUSE"
  })
  void commit(ReservationState state, boolean deadlinePassed, Action expected) {
    assertThat(ReservationTransitions.onCommit(state, deadlinePassed)).isEqualTo(expected);
  }

  @ParameterizedTest(name = "release from {0} -> {1}")
  @CsvSource({
    "RESERVED, APPLY",
    "RELEASED, NO_OP",
    "EXPIRED, NO_OP",
    "REJECTED, NO_OP",
    "COMMITTED, REFUSE",
    "REVERSED, REFUSE"
  })
  void release(ReservationState state, Action expected) {
    assertThat(ReservationTransitions.onRelease(state)).isEqualTo(expected);
  }

  @ParameterizedTest(name = "reverse from {0} -> {1}")
  @CsvSource({
    "COMMITTED, APPLY",
    "REVERSED, NO_OP",
    "RESERVED, REFUSE",
    "RELEASED, REFUSE",
    "EXPIRED, REFUSE",
    "REJECTED, REFUSE"
  })
  void reverse(ReservationState state, Action expected) {
    assertThat(ReservationTransitions.onReverse(state)).isEqualTo(expected);
  }

  @ParameterizedTest(name = "expire from {0} (deadline passed: {1}) -> {2}")
  @CsvSource({
    "RESERVED, true, EXPIRE",
    "RESERVED, false, NO_OP",
    "COMMITTED, true, NO_OP",
    "RELEASED, true, NO_OP",
    "EXPIRED, true, NO_OP",
    "REJECTED, true, NO_OP",
    "REVERSED, true, NO_OP"
  })
  void expire(ReservationState state, boolean deadlinePassed, Action expected) {
    assertThat(ReservationTransitions.onExpire(state, deadlinePassed)).isEqualTo(expected);
  }

  /** Once stock is committed, no command other than reverse may touch it again. */
  @ParameterizedTest
  @CsvSource({"COMMITTED", "REVERSED"})
  void committedStockCanOnlyBeReversed(ReservationState state) {
    assertThat(ReservationTransitions.onRelease(state)).isEqualTo(Action.REFUSE);
    assertThat(ReservationTransitions.onExpire(state, true)).isEqualTo(Action.NO_OP);
  }

  @ParameterizedTest
  @CsvSource({"RELEASED", "EXPIRED", "REJECTED"})
  void stockThatWasNeverTakenCannotBeReversed(ReservationState state) {
    assertThat(ReservationTransitions.onReverse(state)).isEqualTo(Action.REFUSE);
  }
}
