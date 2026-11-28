package io.github.mamir1998.commerceflow.inventory.domain;

/** Kinds of stock change recorded in the append-only movement ledger. */
public enum MovementKind {
  /** Goods received: on-hand increases. */
  RECEIVE,
  /** Manual correction by an inventory admin (stock count, damage); reason is mandatory. */
  ADJUST,
  /** Stock held for an order: reserved increases. */
  RESERVE,
  /** Hold given back (order failed or was cancelled): reserved decreases. */
  RELEASE,
  /** Hold given back because its deadline passed: reserved decreases. */
  EXPIRE,
  /** Order confirmed: on-hand and reserved both decrease. */
  COMMIT,
  /** A committed allocation is undone (compensation): on-hand increases, once. */
  REVERSE
}
