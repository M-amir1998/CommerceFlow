package io.github.mamir1998.commerceflow.inventory.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Database-wide invariant checks, run after every concurrency test. They read the inventory
 * database directly; that is acceptable in a test of the service's own schema.
 */
public final class InventoryInvariants {

  private InventoryInvariants() {}

  public static void assertAll(JdbcClient jdbc) {
    assertConservation(jdbc);
    assertReservedMatchesLiveReservations(jdbc);
  }

  /**
   * Conservation: every stock row equals the sum of its movement history. If any code path changed
   * stock without recording a movement (or recorded one twice), this fails.
   */
  public static void assertConservation(JdbcClient jdbc) {
    List<String> mismatches =
        jdbc.sql(
                """
                SELECT s.sku || ' on_hand=' || s.on_hand || ' vs ' || coalesce(sum(m.on_hand_delta), 0)
                       || ', reserved=' || s.reserved || ' vs ' || coalesce(sum(m.reserved_delta), 0)
                FROM stock_item s
                LEFT JOIN stock_movement m ON m.sku = s.sku
                GROUP BY s.sku, s.on_hand, s.reserved
                HAVING s.on_hand <> coalesce(sum(m.on_hand_delta), 0)
                    OR s.reserved <> coalesce(sum(m.reserved_delta), 0)
                """)
            .query(String.class)
            .list();
    assertThat(mismatches).as("stock rows not matching their movement history").isEmpty();
  }

  /** {@code reserved} on each SKU equals the quantities held by RESERVED reservations, exactly. */
  public static void assertReservedMatchesLiveReservations(JdbcClient jdbc) {
    List<String> mismatches =
        jdbc.sql(
                """
                SELECT s.sku || ' reserved=' || s.reserved || ' held=' || coalesce(h.held, 0)
                FROM stock_item s
                LEFT JOIN (
                    SELECT l.sku, sum(l.quantity) AS held
                    FROM reservation r JOIN reservation_line l ON l.reservation_id = r.id
                    WHERE r.state = 'RESERVED'
                    GROUP BY l.sku) h ON h.sku = s.sku
                WHERE s.reserved <> coalesce(h.held, 0)
                """)
            .query(String.class)
            .list();
    assertThat(mismatches).as("reserved counters not matching live reservations").isEmpty();
  }
}
