package io.github.mamir1998.commerceflow.inventory.domain;

/**
 * Lifecycle of a reservation.
 *
 * <pre>
 *                 ┌──────────► REJECTED            (not enough stock / unknown SKU; nothing held)
 *   reserve ──────┤
 *                 └──────────► RESERVED ──commit──► COMMITTED ──reverse──► REVERSED
 *                                 │  │
 *                       release ──┘  └── deadline passed ──► EXPIRED
 *                          ▼
 *                       RELEASED
 * </pre>
 *
 * Only RESERVED holds stock as "reserved". COMMITTED has removed it from on-hand. REVERSED has put
 * it back exactly once. RELEASED, EXPIRED and REJECTED hold nothing. A reservation can never be
 * both committed and released: every transition starts from a single locked row whose state is
 * checked first.
 */
public enum ReservationState {
  RESERVED,
  REJECTED,
  COMMITTED,
  RELEASED,
  EXPIRED,
  REVERSED
}
