package io.github.mamir1998.commerceflow.payment.adapter.out.persistence;

import io.github.mamir1998.commerceflow.payment.application.PaymentRepository;
import io.github.mamir1998.commerceflow.payment.domain.OperationKind;
import io.github.mamir1998.commerceflow.payment.domain.OperationStatus;
import io.github.mamir1998.commerceflow.payment.domain.PaymentOperation;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** PostgreSQL implementation of {@link PaymentRepository} with explicit SQL. */
@Repository
class JdbcPaymentRepository implements PaymentRepository {

  private static final String COLUMNS =
      "operation_id, order_id, kind, parent_operation_id, amount_minor, currency, status,"
          + " provider_reference, failure_reason, attempts, escalated_at, created_at,"
          + " correlation_id, command_event_id";

  private final JdbcClient jdbc;

  JdbcPaymentRepository(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public Optional<StoredOperation> lockOperation(UUID operationId) {
    return jdbc.sql(
            "SELECT " + COLUMNS + " FROM payment_operation WHERE operation_id = :id FOR UPDATE")
        .param("id", operationId)
        .query(JdbcPaymentRepository::row)
        .optional();
  }

  @Override
  public void insert(
      PaymentOperation op,
      UUID correlationId,
      UUID commandEventId,
      Optional<Instant> leaseUntil,
      Instant nextCheckAt,
      Instant now) {
    jdbc.sql(
            """
            INSERT INTO payment_operation (operation_id, order_id, kind, parent_operation_id,
                amount_minor, currency, status, provider_reference, failure_reason, attempts,
                lease_until, next_check_at, correlation_id, command_event_id, created_at, updated_at)
            VALUES (:id, :orderId, :kind, :parent, :amount, :currency, :status, :reference, :reason,
                0, :lease, :nextCheck, :correlation, :commandEvent, :now, :now)
            """)
        .param("id", op.operationId())
        .param("orderId", op.orderId())
        .param("kind", op.kind().name())
        .param("parent", op.parentOperationId().orElse(null))
        .param("amount", op.amountMinor())
        .param("currency", op.currency())
        .param("status", op.status().name())
        .param("reference", op.providerReference().orElse(null))
        .param("reason", op.failureReason().orElse(null))
        .param("lease", leaseUntil.map(JdbcPaymentRepository::utc).orElse(null))
        .param("nextCheck", utc(nextCheckAt))
        .param("correlation", correlationId)
        .param("commandEvent", commandEventId)
        .param("now", utc(now))
        .update();
  }

  @Override
  public boolean hasLiveChild(UUID parentOperationId, OperationKind kind) {
    return jdbc.sql(
            """
            SELECT EXISTS (SELECT 1 FROM payment_operation
                           WHERE parent_operation_id = :parent AND kind = :kind
                             AND status IN ('PENDING', 'UNKNOWN', 'SUCCEEDED'))
            """)
        .param("parent", parentOperationId)
        .param("kind", kind.name())
        .query(Boolean.class)
        .single();
  }

  @Override
  public long liveRefundTotal(UUID captureOperationId) {
    return jdbc.sql(
            """
            SELECT coalesce(sum(amount_minor), 0) FROM payment_operation
            WHERE parent_operation_id = :capture AND kind = 'REFUND'
              AND status IN ('PENDING', 'UNKNOWN', 'SUCCEEDED')
            """)
        .param("capture", captureOperationId)
        .query(Long.class)
        .single();
  }

  @Override
  public boolean settle(
      UUID operationId,
      OperationStatus status,
      Optional<String> providerReference,
      Optional<String> failureReason,
      Instant now) {
    return jdbc.sql(
                """
                UPDATE payment_operation
                SET status = :status, provider_reference = :reference, failure_reason = :reason,
                    lease_until = NULL, version = version + 1, updated_at = :now
                WHERE operation_id = :id AND status IN ('PENDING', 'UNKNOWN')
                """)
            .param("status", status.name())
            .param("reference", providerReference.orElse(null))
            .param("reason", failureReason.orElse(null))
            .param("now", utc(now))
            .param("id", operationId)
            .update()
        == 1;
  }

  @Override
  public void markUnknown(UUID operationId, Instant nextCheckAt, Instant now) {
    jdbc.sql(
            """
            UPDATE payment_operation
            SET status = 'UNKNOWN', lease_until = NULL, next_check_at = :next,
                version = version + 1, updated_at = :now
            WHERE operation_id = :id AND status = 'PENDING'
            """)
        .param("next", utc(nextCheckAt))
        .param("now", utc(now))
        .param("id", operationId)
        .update();
  }

  @Override
  public void reschedule(UUID operationId, Instant nextCheckAt, Instant now) {
    jdbc.sql(
            """
            UPDATE payment_operation
            SET lease_until = NULL, next_check_at = :next, updated_at = :now
            WHERE operation_id = :id AND status IN ('PENDING', 'UNKNOWN')
            """)
        .param("next", utc(nextCheckAt))
        .param("now", utc(now))
        .param("id", operationId)
        .update();
  }

  @Override
  public List<StoredOperation> claimUnsettled(Instant now, Instant leaseUntil, int limit) {
    return jdbc.sql(
            """
            WITH due AS (
                SELECT operation_id FROM payment_operation
                WHERE status IN ('PENDING', 'UNKNOWN')
                  AND next_check_at <= :now
                  AND (lease_until IS NULL OR lease_until < :now)
                ORDER BY next_check_at
                LIMIT :limit
                FOR UPDATE SKIP LOCKED)
            UPDATE payment_operation p
            SET lease_until = :lease, attempts = p.attempts + 1, updated_at = :now
            FROM due WHERE p.operation_id = due.operation_id
            RETURNING p.operation_id, p.order_id, p.kind, p.parent_operation_id, p.amount_minor,
                      p.currency, p.status, p.provider_reference, p.failure_reason, p.attempts,
                      p.escalated_at, p.created_at, p.correlation_id, p.command_event_id
            """)
        .param("now", utc(now))
        .param("lease", utc(leaseUntil))
        .param("limit", limit)
        .query(JdbcPaymentRepository::row)
        .list();
  }

  @Override
  public boolean markEscalated(UUID operationId, Instant now) {
    return jdbc.sql(
                "UPDATE payment_operation SET escalated_at = :now WHERE operation_id = :id AND escalated_at IS NULL")
            .param("now", utc(now))
            .param("id", operationId)
            .update()
        == 1;
  }

  @Override
  public void appendLedger(PaymentOperation op, String entryType, Instant now) {
    jdbc.sql(
            """
            INSERT INTO payment_ledger_entry (order_id, operation_id, entry_type, amount_minor, currency, occurred_at)
            VALUES (:orderId, :opId, :type, :amount, :currency, :now)
            """)
        .param("orderId", op.orderId())
        .param("opId", op.operationId())
        .param("type", entryType)
        .param("amount", op.amountMinor())
        .param("currency", op.currency())
        .param("now", utc(now))
        .update();
  }

  @Override
  public List<PaymentOperation> findByOrder(UUID orderId) {
    return jdbc
        .sql(
            "SELECT "
                + COLUMNS
                + " FROM payment_operation WHERE order_id = :id ORDER BY created_at, operation_id")
        .param("id", orderId)
        .query(JdbcPaymentRepository::row)
        .list()
        .stream()
        .map(StoredOperation::operation)
        .toList();
  }

  @Override
  public List<LedgerLine> ledgerOf(UUID orderId) {
    return jdbc.sql(
            "SELECT operation_id, entry_type, amount_minor, currency, occurred_at FROM payment_ledger_entry WHERE order_id = :id ORDER BY id")
        .param("id", orderId)
        .query(
            (rs, n) ->
                new LedgerLine(
                    rs.getObject("operation_id", UUID.class),
                    rs.getString("entry_type"),
                    rs.getLong("amount_minor"),
                    rs.getString("currency"),
                    rs.getObject("occurred_at", OffsetDateTime.class).toInstant()))
        .list();
  }

  private static StoredOperation row(ResultSet rs, int rowNum) throws SQLException {
    OffsetDateTime escalated = rs.getObject("escalated_at", OffsetDateTime.class);
    PaymentOperation op =
        new PaymentOperation(
            rs.getObject("operation_id", UUID.class),
            rs.getObject("order_id", UUID.class),
            OperationKind.valueOf(rs.getString("kind")),
            Optional.ofNullable(rs.getObject("parent_operation_id", UUID.class)),
            rs.getLong("amount_minor"),
            rs.getString("currency"),
            OperationStatus.valueOf(rs.getString("status")),
            Optional.ofNullable(rs.getString("provider_reference")),
            Optional.ofNullable(rs.getString("failure_reason")),
            rs.getInt("attempts"),
            Optional.ofNullable(escalated).map(OffsetDateTime::toInstant),
            rs.getObject("created_at", OffsetDateTime.class).toInstant());
    return new StoredOperation(
        op,
        rs.getObject("correlation_id", UUID.class),
        rs.getObject("command_event_id", UUID.class));
  }

  private static OffsetDateTime utc(Instant instant) {
    return instant.atOffset(ZoneOffset.UTC);
  }
}
