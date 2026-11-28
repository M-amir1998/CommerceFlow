package io.github.mamir1998.commerceflow.inventory.adapter.out.persistence;

import io.github.mamir1998.commerceflow.inventory.application.InventoryRepository;
import io.github.mamir1998.commerceflow.inventory.domain.MovementKind;
import io.github.mamir1998.commerceflow.inventory.domain.RejectReason;
import io.github.mamir1998.commerceflow.inventory.domain.Reservation;
import io.github.mamir1998.commerceflow.inventory.domain.ReservationLine;
import io.github.mamir1998.commerceflow.inventory.domain.ReservationState;
import io.github.mamir1998.commerceflow.inventory.domain.Sku;
import io.github.mamir1998.commerceflow.inventory.domain.StockItem;
import io.github.mamir1998.commerceflow.inventory.domain.StockLevel;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * PostgreSQL implementation of {@link InventoryRepository} with explicit SQL. Every locking
 * statement is visible here so it can be reviewed and EXPLAINed; there is no ORM between the code
 * and the locks.
 */
@Repository
class JdbcInventoryRepository implements InventoryRepository {

  static final int MAX_ON_HAND = 1_000_000_000;
  private static final String RESERVATION_COLUMNS =
      "id, order_id, state, reject_reason, expires_at, version, created_at, updated_at";

  private final JdbcClient jdbc;

  JdbcInventoryRepository(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public boolean insertReservationIfAbsent(UUID id, UUID orderId, Instant expiresAt, Instant now) {
    return jdbc.sql(
                """
                INSERT INTO reservation (id, order_id, state, expires_at, version, created_at, updated_at)
                VALUES (:id, :orderId, 'RESERVED', :expiresAt, 0, :now, :now)
                ON CONFLICT (order_id) DO NOTHING
                """)
            .param("id", id)
            .param("orderId", orderId)
            .param("expiresAt", utc(expiresAt))
            .param("now", utc(now))
            .update()
        == 1;
  }

  @Override
  public boolean insertTombstoneIfAbsent(UUID id, UUID orderId, Instant now) {
    return jdbc.sql(
                """
                INSERT INTO reservation (id, order_id, state, expires_at, version, created_at, updated_at)
                VALUES (:id, :orderId, 'RELEASED', NULL, 0, :now, :now)
                ON CONFLICT (order_id) DO NOTHING
                """)
            .param("id", id)
            .param("orderId", orderId)
            .param("now", utc(now))
            .update()
        == 1;
  }

  @Override
  public Optional<Reservation> lockReservation(UUID orderId) {
    return jdbc.sql(
            "SELECT "
                + RESERVATION_COLUMNS
                + " FROM reservation WHERE order_id = :orderId FOR UPDATE")
        .param("orderId", orderId)
        .query(this::reservationRow)
        .optional()
        .map(this::withLines);
  }

  @Override
  public Map<Sku, StockLevel> lockStock(List<Sku> skus) {
    // ORDER BY sku with FOR UPDATE: rows are locked in sorted order, the global lock order.
    Map<Sku, StockLevel> locked = new LinkedHashMap<>();
    jdbc.sql(
            """
            SELECT sku, on_hand, reserved FROM stock_item
            WHERE sku = ANY(:skus)
            ORDER BY sku
            FOR UPDATE
            """)
        .param("skus", skus.stream().map(Sku::value).toArray(String[]::new))
        .query(
            (ResultSet rs) -> {
              locked.put(
                  new Sku(rs.getString("sku")),
                  new StockLevel(rs.getInt("on_hand"), rs.getInt("reserved")));
            });
    return locked;
  }

  @Override
  public void changeStock(Sku sku, int onHandDelta, int reservedDelta, Instant now) {
    int updated =
        jdbc.sql(
                """
                UPDATE stock_item
                SET on_hand = on_hand + :onHandDelta,
                    reserved = reserved + :reservedDelta,
                    version = version + 1,
                    updated_at = :now
                WHERE sku = :sku
                  AND reserved + :reservedDelta >= 0
                  AND on_hand + :onHandDelta >= reserved + :reservedDelta
                """)
            .param("onHandDelta", onHandDelta)
            .param("reservedDelta", reservedDelta)
            .param("now", utc(now))
            .param("sku", sku.value())
            .update();
    if (updated != 1) {
      // Callers lock and check before writing, so this is a programming error, not a business
      // outcome. Throwing rolls the whole transaction back.
      throw new IllegalStateException(
          "Guarded stock update failed for "
              + sku
              + " ("
              + onHandDelta
              + ", "
              + reservedDelta
              + ")");
    }
  }

  @Override
  public void insertLines(UUID reservationId, List<ReservationLine> lines) {
    for (ReservationLine line : lines) {
      jdbc.sql(
              "INSERT INTO reservation_line (reservation_id, sku, quantity) VALUES (:id, :sku, :qty)")
          .param("id", reservationId)
          .param("sku", line.sku().value())
          .param("qty", line.quantity())
          .update();
    }
  }

  @Override
  public void updateState(
      UUID reservationId, ReservationState state, Optional<RejectReason> reason, Instant now) {
    jdbc.sql(
            """
            UPDATE reservation
            SET state = :state, reject_reason = :reason, version = version + 1, updated_at = :now
            WHERE id = :id
            """)
        .param("state", state.name())
        .param("reason", reason.map(Enum::name).orElse(null))
        .param("now", utc(now))
        .param("id", reservationId)
        .update();
  }

  @Override
  public void recordMovement(
      Sku sku,
      MovementKind kind,
      int onHandDelta,
      int reservedDelta,
      Optional<UUID> orderId,
      Optional<String> reason,
      Instant now) {
    jdbc.sql(
            """
            INSERT INTO stock_movement (sku, kind, on_hand_delta, reserved_delta, order_id, reason, occurred_at)
            VALUES (:sku, :kind, :onHandDelta, :reservedDelta, :orderId, :reason, :now)
            """)
        .param("sku", sku.value())
        .param("kind", kind.name())
        .param("onHandDelta", onHandDelta)
        .param("reservedDelta", reservedDelta)
        .param("orderId", orderId.orElse(null))
        .param("reason", reason.orElse(null))
        .param("now", utc(now))
        .update();
  }

  @Override
  public Optional<Reservation> findReservation(UUID orderId) {
    return jdbc.sql("SELECT " + RESERVATION_COLUMNS + " FROM reservation WHERE order_id = :orderId")
        .param("orderId", orderId)
        .query(this::reservationRow)
        .optional()
        .map(this::withLines);
  }

  @Override
  public Optional<StockItem> findStock(Sku sku) {
    return jdbc.sql(
            "SELECT sku, on_hand, reserved, version, updated_at FROM stock_item WHERE sku = :sku")
        .param("sku", sku.value())
        .query(JdbcInventoryRepository::stockRow)
        .optional();
  }

  @Override
  public Optional<StockItem> receive(Sku sku, int quantity, Instant now) {
    try {
      return jdbc.sql(
              """
              INSERT INTO stock_item (sku, on_hand, reserved, version, updated_at)
              VALUES (:sku, :qty, 0, 0, :now)
              ON CONFLICT (sku) DO UPDATE
                SET on_hand = stock_item.on_hand + EXCLUDED.on_hand,
                    version = stock_item.version + 1,
                    updated_at = EXCLUDED.updated_at
              RETURNING sku, on_hand, reserved, version, updated_at
              """)
          .param("sku", sku.value())
          .param("qty", quantity)
          .param("now", utc(now))
          .query(JdbcInventoryRepository::stockRow)
          .optional();
    } catch (DataIntegrityViolationException e) {
      // Only the upper bound is an expected business refusal; anything else is a bug.
      if (String.valueOf(e.getMostSpecificCause().getMessage())
          .contains("ck_stock_item_on_hand_bounded")) {
        return Optional.empty();
      }
      throw e;
    }
  }

  @Override
  public Optional<StockItem> adjust(Sku sku, int delta, Instant now) {
    return jdbc.sql(
            """
            UPDATE stock_item
            SET on_hand = on_hand + :delta, version = version + 1, updated_at = :now
            WHERE sku = :sku
              AND on_hand + :delta >= reserved
              AND on_hand + :delta <= :max
            RETURNING sku, on_hand, reserved, version, updated_at
            """)
        .param("delta", delta)
        .param("now", utc(now))
        .param("sku", sku.value())
        .param("max", MAX_ON_HAND)
        .query(JdbcInventoryRepository::stockRow)
        .optional();
  }

  @Override
  public List<UUID> findOverdueReservations(Instant now, int limit) {
    return jdbc.sql(
            """
            SELECT order_id FROM reservation
            WHERE state = 'RESERVED' AND expires_at <= :now
            ORDER BY expires_at
            LIMIT :limit
            """)
        .param("now", utc(now))
        .param("limit", limit)
        .query(UUID.class)
        .list();
  }

  @Override
  public Optional<Reservation> lockOverdueReservation(UUID orderId, Instant now) {
    return jdbc.sql(
            "SELECT "
                + RESERVATION_COLUMNS
                + " FROM reservation"
                + " WHERE order_id = :orderId AND state = 'RESERVED' AND expires_at <= :now"
                + " FOR UPDATE SKIP LOCKED")
        .param("orderId", orderId)
        .param("now", utc(now))
        .query(this::reservationRow)
        .optional()
        .map(this::withLines);
  }

  // ---- mapping ------------------------------------------------------------------------------

  private Reservation reservationRow(ResultSet rs, int rowNum) throws SQLException {
    String reason = rs.getString("reject_reason");
    OffsetDateTime expires = rs.getObject("expires_at", OffsetDateTime.class);
    return new Reservation(
        rs.getObject("id", UUID.class),
        rs.getObject("order_id", UUID.class),
        ReservationState.valueOf(rs.getString("state")),
        Optional.ofNullable(reason).map(RejectReason::valueOf),
        List.of(),
        Optional.ofNullable(expires).map(OffsetDateTime::toInstant),
        rs.getLong("version"),
        rs.getObject("created_at", OffsetDateTime.class).toInstant(),
        rs.getObject("updated_at", OffsetDateTime.class).toInstant());
  }

  private Reservation withLines(Reservation r) {
    List<ReservationLine> lines =
        jdbc.sql(
                "SELECT sku, quantity FROM reservation_line WHERE reservation_id = :id ORDER BY sku")
            .param("id", r.id())
            .query(
                (rs, rowNum) ->
                    new ReservationLine(new Sku(rs.getString("sku")), rs.getInt("quantity")))
            .list();
    return new Reservation(
        r.id(),
        r.orderId(),
        r.state(),
        r.rejectReason(),
        lines,
        r.expiresAt(),
        r.version(),
        r.createdAt(),
        r.updatedAt());
  }

  private static StockItem stockRow(ResultSet rs, int rowNum) throws SQLException {
    return new StockItem(
        new Sku(rs.getString("sku")),
        new StockLevel(rs.getInt("on_hand"), rs.getInt("reserved")),
        rs.getLong("version"),
        rs.getObject("updated_at", OffsetDateTime.class).toInstant());
  }

  private static OffsetDateTime utc(Instant instant) {
    return instant.atOffset(ZoneOffset.UTC);
  }
}
