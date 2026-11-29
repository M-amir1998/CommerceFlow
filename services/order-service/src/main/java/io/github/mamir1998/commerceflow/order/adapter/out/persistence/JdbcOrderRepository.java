package io.github.mamir1998.commerceflow.order.adapter.out.persistence;

import io.github.mamir1998.commerceflow.contracts.events.EnvelopeCodec;
import io.github.mamir1998.commerceflow.order.application.OrderCursor;
import io.github.mamir1998.commerceflow.order.application.OrderRepository;
import io.github.mamir1998.commerceflow.order.application.OutboxMessage;
import io.github.mamir1998.commerceflow.order.domain.Money;
import io.github.mamir1998.commerceflow.order.domain.Order;
import io.github.mamir1998.commerceflow.order.domain.OrderLine;
import io.github.mamir1998.commerceflow.order.domain.OrderState;
import io.github.mamir1998.commerceflow.order.domain.Sku;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** PostgreSQL implementation of {@link OrderRepository} with explicit SQL. */
@Repository
class JdbcOrderRepository implements OrderRepository {

  private static final String ORDER_COLUMNS =
      "id, customer_id, state, currency, total_minor, version, created_at, updated_at";

  private final JdbcClient jdbc;
  private final EnvelopeCodec codec;

  JdbcOrderRepository(JdbcClient jdbc, EnvelopeCodec codec) {
    this.jdbc = jdbc;
    this.codec = codec;
  }

  @Override
  public boolean claimIdempotencyKey(
      String customerId,
      String keyHash,
      String requestHash,
      UUID orderId,
      Instant now,
      Instant expiresAt) {
    return jdbc.sql(
                """
                INSERT INTO idempotency_record
                    (customer_id, key_hash, request_hash, order_id, created_at, expires_at)
                VALUES (:customer, :keyHash, :requestHash, :orderId, :now, :expiresAt)
                ON CONFLICT (customer_id, key_hash) DO NOTHING
                """)
            .param("customer", customerId)
            .param("keyHash", keyHash)
            .param("requestHash", requestHash)
            .param("orderId", orderId)
            .param("now", utc(now))
            .param("expiresAt", utc(expiresAt))
            .update()
        == 1;
  }

  @Override
  public Optional<IdempotencyRecord> findIdempotencyRecord(String customerId, String keyHash) {
    return jdbc.sql(
            """
            SELECT order_id, request_hash FROM idempotency_record
            WHERE customer_id = :customer AND key_hash = :keyHash
            """)
        .param("customer", customerId)
        .param("keyHash", keyHash)
        .query(
            (rs, n) ->
                new IdempotencyRecord(
                    rs.getObject("order_id", UUID.class), rs.getString("request_hash")))
        .optional();
  }

  @Override
  public void insertOrder(Order order) {
    jdbc.sql(
            """
            INSERT INTO customer_order (id, customer_id, state, currency, total_minor, version,
                                        created_at, updated_at)
            VALUES (:id, :customer, :state, :currency, :total, :version, :createdAt, :updatedAt)
            """)
        .param("id", order.id())
        .param("customer", order.customerId())
        .param("state", order.state().name())
        .param("currency", order.total().currency().getCurrencyCode())
        .param("total", order.total().minorUnits())
        .param("version", order.version())
        .param("createdAt", utc(order.createdAt()))
        .param("updatedAt", utc(order.updatedAt()))
        .update();
    for (OrderLine line : order.lines()) {
      jdbc.sql(
              """
              INSERT INTO order_line (order_id, sku, quantity, unit_price_minor, catalog_version,
                                      line_total_minor)
              VALUES (:orderId, :sku, :qty, :unitPrice, :catalogVersion, :lineTotal)
              """)
          .param("orderId", order.id())
          .param("sku", line.sku().value())
          .param("qty", line.quantity())
          .param("unitPrice", line.unitPrice().minorUnits())
          .param("catalogVersion", line.catalogVersion())
          .param("lineTotal", line.lineTotal().minorUnits())
          .update();
    }
  }

  @Override
  public void insertOutbox(OutboxMessage m) {
    jdbc.sql(
            """
            INSERT INTO outbox_message (id, aggregate_type, aggregate_id, aggregate_version,
                message_type, schema_version, topic, message_key, payload, correlation_id,
                causation_id, status, attempts, next_attempt_at, created_at)
            VALUES (:id, :aggregateType, :aggregateId, :aggregateVersion, :type, :schemaVersion,
                :topic, :key, CAST(:payload AS jsonb), :correlationId, :causationId, 'PENDING', 0,
                :createdAt, :createdAt)
            """)
        .param("id", m.id())
        .param("aggregateType", m.aggregateType())
        .param("aggregateId", m.aggregateId())
        .param("aggregateVersion", m.aggregateVersion())
        .param("type", m.type())
        .param("schemaVersion", m.schemaVersion())
        .param("topic", m.topic())
        .param("key", m.key())
        .param("payload", codec.payloadJson(m.payload()))
        .param("correlationId", m.correlationId())
        .param("causationId", m.causationId().orElse(null))
        .param("createdAt", utc(m.createdAt()))
        .update();
  }

  @Override
  public Optional<Order> findOrder(UUID orderId) {
    List<Order> found =
        loadWithLines(
            jdbc.sql("SELECT " + ORDER_COLUMNS + " FROM customer_order WHERE id = :id")
                .param("id", orderId)
                .query(OrderRow::from)
                .list());
    return found.stream().findFirst();
  }

  @Override
  public List<Order> findOrdersByCustomer(
      String customerId, Optional<OrderCursor> after, int limit) {
    // Row-value comparison matches the index (customer_id, created_at DESC, id DESC).
    String sql =
        "SELECT "
            + ORDER_COLUMNS
            + " FROM customer_order WHERE customer_id = :customer"
            + (after.isPresent() ? " AND (created_at, id) < (:afterCreated, :afterId)" : "")
            + " ORDER BY created_at DESC, id DESC LIMIT :limit";
    JdbcClient.StatementSpec spec =
        jdbc.sql(sql).param("customer", customerId).param("limit", limit);
    if (after.isPresent()) {
      spec =
          spec.param("afterCreated", utc(after.get().createdAt()))
              .param("afterId", after.get().id());
    }
    return loadWithLines(spec.query(OrderRow::from).list());
  }

  /** Loads the lines of all given orders in one query (no N+1). */
  private List<Order> loadWithLines(List<OrderRow> rows) {
    if (rows.isEmpty()) {
      return List.of();
    }
    Map<UUID, List<OrderLine>> lines = new LinkedHashMap<>();
    rows.forEach(r -> lines.put(r.id(), new ArrayList<>()));
    Map<UUID, String> currencies = new LinkedHashMap<>();
    rows.forEach(r -> currencies.put(r.id(), r.currency()));
    jdbc.sql(
            """
            SELECT order_id, sku, quantity, unit_price_minor, catalog_version
            FROM order_line WHERE order_id = ANY(:ids) ORDER BY order_id, sku
            """)
        .param("ids", rows.stream().map(OrderRow::id).toArray(UUID[]::new))
        .query(
            (ResultSet rs) -> {
              UUID orderId = rs.getObject("order_id", UUID.class);
              lines
                  .get(orderId)
                  .add(
                      new OrderLine(
                          new Sku(rs.getString("sku")),
                          rs.getInt("quantity"),
                          Money.ofMinor(rs.getLong("unit_price_minor"), currencies.get(orderId)),
                          rs.getLong("catalog_version")));
            });
    return rows.stream()
        .map(
            r ->
                new Order(
                    r.id(),
                    r.customerId(),
                    r.state(),
                    lines.get(r.id()),
                    Money.ofMinor(r.totalMinor(), r.currency()),
                    r.version(),
                    r.createdAt(),
                    r.updatedAt()))
        .toList();
  }

  private record OrderRow(
      UUID id,
      String customerId,
      OrderState state,
      String currency,
      long totalMinor,
      long version,
      Instant createdAt,
      Instant updatedAt) {

    static OrderRow from(ResultSet rs, int rowNum) throws SQLException {
      return new OrderRow(
          rs.getObject("id", UUID.class),
          rs.getString("customer_id"),
          OrderState.valueOf(rs.getString("state")),
          rs.getString("currency"),
          rs.getLong("total_minor"),
          rs.getLong("version"),
          rs.getObject("created_at", OffsetDateTime.class).toInstant(),
          rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }
  }

  private static OffsetDateTime utc(Instant instant) {
    return instant.atOffset(ZoneOffset.UTC);
  }
}
