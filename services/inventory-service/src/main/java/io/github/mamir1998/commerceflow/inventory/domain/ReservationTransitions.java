package io.github.mamir1998.commerceflow.inventory.domain;

/**
 * The reservation transition table, as pure functions. Given the current (locked) state, each
 * function says what a command must do. Keeping the table here makes every allowed and forbidden
 * transition unit-testable without a database.
 *
 * <table>
 *   <caption>Transitions</caption>
 *   <tr><th>Command</th><th>RESERVED</th><th>COMMITTED</th><th>RELEASED</th><th>EXPIRED</th>
 *       <th>REJECTED</th><th>REVERSED</th></tr>
 *   <tr><td>commit</td><td>APPLY (or EXPIRE if past deadline)</td><td>NO_OP</td><td>REFUSE</td>
 *       <td>NO_OP (same answer: EXPIRED)</td><td>REFUSE</td><td>REFUSE</td></tr>
 *   <tr><td>release</td><td>APPLY</td><td>REFUSE</td><td>NO_OP</td><td>NO_OP</td><td>NO_OP</td>
 *       <td>REFUSE</td></tr>
 *   <tr><td>reverse</td><td>REFUSE</td><td>APPLY</td><td>REFUSE</td><td>REFUSE</td>
 *       <td>REFUSE</td><td>NO_OP</td></tr>
 *   <tr><td>expire</td><td>EXPIRE if past deadline, else NO_OP</td><td colspan="5">NO_OP</td></tr>
 * </table>
 *
 * NO_OP means "already in the target state": the caller replays the stored answer, which is what
 * makes duplicate commands harmless. REFUSE means the command contradicts what already happened,
 * e.g. releasing stock that was already committed to a confirmed order.
 */
public final class ReservationTransitions {

  private ReservationTransitions() {}

  /** What a command does to the stored reservation. */
  public enum Action {
    /** Perform the transition and its stock movement. */
    APPLY,
    /** Return held stock because the deadline has passed (also used for a late commit). */
    EXPIRE,
    /** Nothing to do; the command was already applied (or is moot). */
    NO_OP,
    /** Not allowed from the current state. */
    REFUSE
  }

  public static Action onCommit(ReservationState state, boolean deadlinePassed) {
    return switch (state) {
      case RESERVED -> deadlinePassed ? Action.EXPIRE : Action.APPLY;
      case COMMITTED, EXPIRED -> Action.NO_OP;
      case RELEASED, REJECTED, REVERSED -> Action.REFUSE;
    };
  }

  public static Action onRelease(ReservationState state) {
    return switch (state) {
      case RESERVED -> Action.APPLY;
      case RELEASED, EXPIRED, REJECTED -> Action.NO_OP;
      case COMMITTED, REVERSED -> Action.REFUSE;
    };
  }

  public static Action onReverse(ReservationState state) {
    return switch (state) {
      case COMMITTED -> Action.APPLY;
      case REVERSED -> Action.NO_OP;
      case RESERVED, RELEASED, EXPIRED, REJECTED -> Action.REFUSE;
    };
  }

  public static Action onExpire(ReservationState state, boolean deadlinePassed) {
    return state == ReservationState.RESERVED && deadlinePassed ? Action.EXPIRE : Action.NO_OP;
  }
}
