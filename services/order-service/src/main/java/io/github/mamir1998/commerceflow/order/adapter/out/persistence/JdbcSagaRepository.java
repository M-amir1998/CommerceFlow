package io.github.mamir1998.commerceflow.order.adapter.out.persistence;

import io.github.mamir1998.commerceflow.order.application.OrderRepository;
import io.github.mamir1998.commerceflow.order.application.saga.CheckoutSaga.Compensation;
import io.github.mamir1998.commerceflow.order.application.saga.CheckoutSaga.SagaState;
import io.github.mamir1998.commerceflow.order.application.saga.SagaRepository;
import io.github.mamir1998.commerceflow.order.domain.Order;
import io.github.mamir1998.commerceflow.order.domain.OrderState;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * PostgreSQL implementation of {@link SagaRepository}; saga columns live on {@code customer_order}.
 */
@Repository
class JdbcSagaRepository implements SagaRepository {

  private final JdbcClient jdbc;
  private final OrderRepository orders;

  JdbcSagaRepository(JdbcClient jdbc, OrderRepository orders) {
    this.jdbc = jdbc;
    this.orders = orders;
  }

  private record Columns(
      SagaState saga, Instant reservationExpiresAt, Optional<Instant> deadline) {}

  @Override
  public Optional<SagaRecord> lock(UUID orderId) {
    Optional<Columns> columns =
        jdbc.sql(
                """
                SELECT state, authorization_operation_id, capture_operation_id, void_operation_id,
                       pending_compensations, step_attempts, failure_reason, review_note,
                       reservation_expires_at, step_deadline_at
                FROM customer_order WHERE id = :id FOR UPDATE
                """)
            .param("id", orderId)
            .query(JdbcSagaRepository::columns)
            .optional();
    if (columns.isEmpty()) {
      return Optional.empty();
    }
    Order order = orders.findOrder(orderId).orElseThrow();
    Columns c = columns.get();
    return Optional.of(new SagaRecord(order, c.saga(), c.reservationExpiresAt(), c.deadline()));
  }

  @Override
  public void start(UUID orderId, Instant reservationExpiresAt, Instant stepDeadlineAt) {
    jdbc.sql(
            """
            UPDATE customer_order
            SET reservation_expires_at = :expires, step_deadline_at = :deadline, step_attempts = 0
            WHERE id = :id
            """)
        .param("expires", utc(reservationExpiresAt))
        .param("deadline", utc(stepDeadlineAt))
        .param("id", orderId)
        .update();
  }

  @Override
  public long save(
      UUID orderId,
      SagaState next,
      Optional<Instant> stepDeadlineAt,
      Optional<UUID> lastEventId,
      Instant now) {
    return jdbc.sql(
            """
            UPDATE customer_order
            SET state = :state,
                authorization_operation_id = :auth,
                capture_operation_id = :capture,
                void_operation_id = :void,
                pending_compensations = :pending,
                step_attempts = :attempts,
                step_deadline_at = :deadline,
                failure_reason = :failure,
                review_note = :note,
                last_event_id = coalesce(:lastEvent, last_event_id),
                version = version + 1,
                updated_at = :now
            WHERE id = :id
            RETURNING version
            """)
        .param("state", next.state().name())
        .param("auth", next.authorizationId().orElse(null))
        .param("capture", next.captureId().orElse(null))
        .param("void", next.voidId().orElse(null))
        .param(
            "pending",
            next.pending().stream().map(Enum::name).sorted().collect(Collectors.joining(",")))
        .param("attempts", next.stepAttempts())
        .param("deadline", stepDeadlineAt.map(JdbcSagaRepository::utc).orElse(null))
        .param("failure", next.failureReason().orElse(null))
        .param(
            "note",
            next.reviewNote().map(n -> n.length() > 300 ? n.substring(0, 300) : n).orElse(null))
        .param("lastEvent", lastEventId.orElse(null))
        .param("now", utc(now))
        .param("id", orderId)
        .query(Long.class)
        .single();
  }

  @Override
  public List<UUID> overdue(Instant now, int limit) {
    return jdbc.sql(
            """
            SELECT id FROM customer_order
            WHERE state IN ('RESERVING', 'AUTHORIZING', 'COMMITTING_STOCK', 'CAPTURING', 'COMPENSATING')
              AND step_deadline_at <= :now
            ORDER BY step_deadline_at
            LIMIT :limit
            """)
        .param("now", utc(now))
        .param("limit", limit)
        .query(UUID.class)
        .list();
  }

  @Override
  public void audit(UUID orderId, String actor, String action, String detail, Instant now) {
    jdbc.sql(
            """
            INSERT INTO saga_audit (order_id, actor, action, detail, occurred_at)
            VALUES (:order, :actor, :action, :detail, :now)
            """)
        .param("order", orderId)
        .param("actor", actor)
        .param("action", action)
        .param("detail", detail)
        .param("now", utc(now))
        .update();
  }

  @Override
  public List<AuditEntry> auditTrail(UUID orderId) {
    return jdbc.sql(
            "SELECT actor, action, detail, occurred_at FROM saga_audit WHERE order_id = :id ORDER BY id")
        .param("id", orderId)
        .query(
            (rs, n) ->
                new AuditEntry(
                    rs.getString("actor"),
                    rs.getString("action"),
                    rs.getString("detail"),
                    rs.getObject("occurred_at", OffsetDateTime.class).toInstant()))
        .list();
  }

  private static Columns columns(ResultSet rs, int rowNum) throws SQLException {
    String pending = rs.getString("pending_compensations");
    Set<Compensation> compensations =
        pending == null || pending.isBlank()
            ? Set.of()
            : Arrays.stream(pending.split(","))
                .map(Compensation::valueOf)
                .collect(Collectors.toCollection(() -> EnumSet.noneOf(Compensation.class)));
    SagaState saga =
        new SagaState(
            OrderState.valueOf(rs.getString("state")),
            Optional.ofNullable(rs.getObject("authorization_operation_id", UUID.class)),
            Optional.ofNullable(rs.getObject("capture_operation_id", UUID.class)),
            Optional.ofNullable(rs.getObject("void_operation_id", UUID.class)),
            compensations,
            rs.getInt("step_attempts"),
            Optional.ofNullable(rs.getString("failure_reason")),
            Optional.ofNullable(rs.getString("review_note")));
    OffsetDateTime expires = rs.getObject("reservation_expires_at", OffsetDateTime.class);
    OffsetDateTime deadline = rs.getObject("step_deadline_at", OffsetDateTime.class);
    return new Columns(
        saga,
        expires == null ? Instant.EPOCH : expires.toInstant(),
        Optional.ofNullable(deadline).map(OffsetDateTime::toInstant));
  }

  private static OffsetDateTime utc(Instant instant) {
    return instant.atOffset(ZoneOffset.UTC);
  }
}
