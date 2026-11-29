package io.github.mamir1998.commerceflow.order.application.saga;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.mamir1998.commerceflow.contracts.events.EnvelopeCodec;
import io.github.mamir1998.commerceflow.contracts.events.EventEnvelope;
import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.InventoryCommitted;
import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.InventoryReleased;
import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.InventoryReservationRejected;
import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.InventoryReserved;
import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.InventoryReversed;
import io.github.mamir1998.commerceflow.contracts.events.PaymentMessages.PaymentAuthorized;
import io.github.mamir1998.commerceflow.contracts.events.PaymentMessages.PaymentCaptured;
import io.github.mamir1998.commerceflow.contracts.events.PaymentMessages.PaymentDeclined;
import io.github.mamir1998.commerceflow.contracts.events.PaymentMessages.PaymentOperationFailed;
import io.github.mamir1998.commerceflow.contracts.events.PaymentMessages.PaymentOutcomeUnknown;
import io.github.mamir1998.commerceflow.contracts.events.PaymentMessages.PaymentVoided;
import io.github.mamir1998.commerceflow.order.application.OrderService;
import io.github.mamir1998.commerceflow.order.application.Requester;
import io.github.mamir1998.commerceflow.order.domain.IdempotencyKey;
import io.github.mamir1998.commerceflow.order.domain.OrderRequest;
import io.github.mamir1998.commerceflow.order.domain.OrderState;
import io.github.mamir1998.commerceflow.order.domain.Sku;
import io.github.mamir1998.commerceflow.order.support.PostgresIntegrationTest;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * The saga end to end inside the order service (facts fed directly, real PostgreSQL): state on the
 * order row, commands in the outbox, deduplication and stale-event handling.
 */
class SagaCoordinatorIT extends PostgresIntegrationTest {

  @Autowired private OrderService orders;
  @Autowired private SagaCoordinator saga;
  private final EnvelopeCodec codec = new EnvelopeCodec();
  private UUID orderId;

  @BeforeEach
  void placeOrder() {
    resetDatabase();
    jdbc.sql("DELETE FROM inbox_message").update();
    catalog.put("MUG-1", 1299, true);
    orderId =
        orders
            .place(
                new Requester("carol", false),
                new IdempotencyKey("saga-" + UUID.randomUUID()),
                OrderRequest.normalize(List.of(new OrderRequest.Item(Sku.of("MUG-1"), 2))))
            .order()
            .id();
  }

  private EventEnvelope fact(Record payload) {
    return codec.wrap(
        payload, "test", "Order", orderId, 1, orderId, null, UUID.randomUUID(), Instant.now());
  }

  private String state() {
    return jdbc.sql("SELECT state FROM customer_order WHERE id = :id")
        .param("id", orderId)
        .query(String.class)
        .single();
  }

  private List<String> outbox() {
    return jdbc.sql("SELECT message_type FROM outbox_message WHERE aggregate_id = :id ORDER BY seq")
        .param("id", orderId)
        .query(String.class)
        .list();
  }

  private UUID column(String name) {
    return jdbc.sql("SELECT " + name + " FROM customer_order WHERE id = :id")
        .param("id", orderId)
        .query(UUID.class)
        .single();
  }

  @Test
  void placingAnOrderStartsTheSagaInTheSameTransaction() {
    assertThat(state()).isEqualTo("RESERVING");
    assertThat(outbox()).containsExactly("OrderPlaced", "ReserveInventory");
    Instant deadline =
        jdbc.sql("SELECT step_deadline_at FROM customer_order WHERE id = :id")
            .param("id", orderId)
            .query(java.time.OffsetDateTime.class)
            .single()
            .toInstant();
    assertThat(deadline).isAfter(Instant.now().minusSeconds(60));
  }

  @Test
  void happyPathConfirmsTheOrderWithOneCommandPerStep() {
    saga.onFact(fact(new InventoryReserved(orderId, UUID.randomUUID())));
    UUID auth = column("authorization_operation_id");
    saga.onFact(fact(new PaymentAuthorized(orderId, auth, "sim-auth")));
    saga.onFact(fact(new InventoryCommitted(orderId)));
    UUID capture = column("capture_operation_id");
    saga.onFact(fact(new PaymentCaptured(orderId, capture, "sim-cap")));

    assertThat(state()).isEqualTo("CONFIRMED");
    assertThat(outbox())
        .containsExactly(
            "OrderPlaced",
            "ReserveInventory",
            "AuthorizePayment",
            "CommitInventory",
            "CapturePayment",
            "OrderConfirmed");
    String confirmed =
        jdbc.sql(
                "SELECT payload->>'customerRef' FROM outbox_message WHERE aggregate_id = :id AND message_type = 'OrderConfirmed'")
            .param("id", orderId)
            .query(String.class)
            .single();
    assertThat(confirmed).isEqualTo("carol");
    assertThat(
            jdbc.sql(
                    "SELECT count(*) FROM customer_order WHERE id = :id AND step_deadline_at IS NULL")
                .param("id", orderId)
                .query(Long.class)
                .single())
        .as("no deadline once confirmed")
        .isEqualTo(1);
  }

  @Test
  void duplicateFactsAreNoOps() {
    EventEnvelope reserved = fact(new InventoryReserved(orderId, UUID.randomUUID()));

    assertThat(saga.onFact(reserved)).isTrue();
    assertThat(saga.onFact(reserved)).isFalse();

    assertThat(outbox()).containsExactly("OrderPlaced", "ReserveInventory", "AuthorizePayment");
  }

  @Test
  void staleAndForeignFactsAreIgnoredAndChangeNothing() {
    saga.onFact(fact(new InventoryReserved(orderId, UUID.randomUUID())));
    // Re-sent reserve answered again (new event id): stale now.
    saga.onFact(fact(new InventoryReserved(orderId, UUID.randomUUID())));
    // Authorization fact for an operation this saga never started.
    saga.onFact(fact(new PaymentAuthorized(orderId, UUID.randomUUID(), "x")));
    // Fact for an order this service does not know.
    saga.onFact(
        codec.wrap(
            new InventoryCommitted(UUID.randomUUID()),
            "test",
            "Order",
            UUID.randomUUID(),
            1,
            orderId,
            null,
            UUID.randomUUID(),
            Instant.now()));

    assertThat(state()).isEqualTo(OrderState.AUTHORIZING.name());
    assertThat(outbox()).containsExactly("OrderPlaced", "ReserveInventory", "AuthorizePayment");
  }

  @Test
  void insufficientStockFailsTheOrderAndAnnouncesIt() {
    saga.onFact(fact(new InventoryReservationRejected(orderId, "INSUFFICIENT_STOCK")));

    assertThat(state()).isEqualTo("FAILED");
    assertThat(outbox()).containsExactly("OrderPlaced", "ReserveInventory", "OrderFailed");
  }

  @Test
  void commandsCarryCausationAndAggregateVersion() {
    EventEnvelope reserved = fact(new InventoryReserved(orderId, UUID.randomUUID()));
    saga.onFact(reserved);

    var row =
        jdbc.sql(
                "SELECT causation_id, aggregate_version FROM outbox_message WHERE aggregate_id = :id AND message_type = 'AuthorizePayment'")
            .param("id", orderId)
            .query(
                (rs, n) ->
                    List.of(rs.getObject(1, UUID.class).toString(), Long.toString(rs.getLong(2))))
            .single();
    assertThat(row.get(0)).isEqualTo(reserved.eventId().toString());
    assertThat(Long.parseLong(row.get(1))).isGreaterThan(1);
  }

  // ---- compensation, deadlines, operator retry (part 2) --------------------------------------

  private void reachCapturing() {
    saga.onFact(fact(new InventoryReserved(orderId, UUID.randomUUID())));
    saga.onFact(fact(new PaymentAuthorized(orderId, column("authorization_operation_id"), "a")));
    saga.onFact(fact(new InventoryCommitted(orderId)));
  }

  private void makeOverdue() {
    jdbc.sql(
            "UPDATE customer_order SET step_deadline_at = now() - interval '1 second' WHERE id = :id")
        .param("id", orderId)
        .update();
  }

  @Test
  void declinedPaymentReleasesStockAndOnlyThenFails() {
    saga.onFact(fact(new InventoryReserved(orderId, UUID.randomUUID())));
    saga.onFact(
        fact(
            new PaymentDeclined(
                orderId, column("authorization_operation_id"), "INSUFFICIENT_FUNDS")));
    assertThat(state()).isEqualTo("COMPENSATING");

    saga.onFact(fact(new InventoryReleased(orderId)));

    assertThat(state()).isEqualTo("FAILED");
    assertThat(outbox())
        .containsExactly(
            "OrderPlaced",
            "ReserveInventory",
            "AuthorizePayment",
            "ReleaseInventory",
            "OrderFailed");
  }

  @Test
  void captureFailureReversesStockAndVoidsTheAuthorization() {
    reachCapturing();
    UUID capture = column("capture_operation_id");
    saga.onFact(fact(new PaymentOperationFailed(orderId, capture, "CAPTURE", "CAPTURE_REJECTED")));
    UUID voidOp = column("void_operation_id");

    saga.onFact(fact(new InventoryReversed(orderId)));
    assertThat(state()).isEqualTo("COMPENSATING");
    saga.onFact(fact(new PaymentVoided(orderId, voidOp)));

    assertThat(state()).isEqualTo("FAILED");
    assertThat(outbox()).endsWith("ReverseInventory", "VoidPayment", "OrderFailed");
  }

  @Test
  void unknownPaymentOutcomeSendsTheOrderToManualReview() {
    saga.onFact(fact(new InventoryReserved(orderId, UUID.randomUUID())));
    saga.onFact(
        fact(
            new PaymentOutcomeUnknown(orderId, column("authorization_operation_id"), "AUTHORIZE")));

    assertThat(state()).isEqualTo("MANUAL_REVIEW");
    assertThat(outbox()).endsWith("OrderNeedsReview");
  }

  @Test
  void overdueStepsAreResentWithTheSameOperationId() {
    saga.onFact(fact(new InventoryReserved(orderId, UUID.randomUUID())));
    UUID auth = column("authorization_operation_id");
    makeOverdue();

    assertThat(saga.processDeadlines()).isEqualTo(1);
    assertThat(saga.processDeadlines()).as("new deadline is in the future").isZero();

    List<String> authorizeOps =
        jdbc.sql(
                "SELECT payload->>'operationId' FROM outbox_message WHERE aggregate_id = :id AND message_type = 'AuthorizePayment'")
            .param("id", orderId)
            .query(String.class)
            .list();
    assertThat(authorizeOps).hasSize(2).containsOnly(auth.toString());
    assertThat(state()).isEqualTo("AUTHORIZING");
  }

  @Test
  void anUnansweredReservationIsReleasedWhenItsBudgetIsExhausted() {
    jdbc.sql("UPDATE customer_order SET step_attempts = 5 WHERE id = :id")
        .param("id", orderId)
        .update();
    makeOverdue();

    saga.processDeadlines();

    assertThat(state()).isEqualTo("COMPENSATING");
    assertThat(outbox()).endsWith("ReleaseInventory");
  }

  @Test
  void operatorRetryResendsPendingCommandsAndIsAudited() {
    saga.onFact(fact(new InventoryReserved(orderId, UUID.randomUUID())));

    var result = saga.retry(orderId, "ops-anna");

    assertThat(result.resent()).isTrue();
    assertThat(outbox())
        .containsExactly("OrderPlaced", "ReserveInventory", "AuthorizePayment", "AuthorizePayment");
    List<String> audit =
        jdbc.sql("SELECT actor || ':' || action FROM saga_audit WHERE order_id = :id ORDER BY id")
            .param("id", orderId)
            .query(String.class)
            .list();
    assertThat(audit).containsExactly("ops-anna:RETRY");
  }

  @Test
  void operatorRetryIsRefusedAndAuditedForFinishedSagas() {
    saga.onFact(fact(new InventoryReservationRejected(orderId, "INSUFFICIENT_STOCK")));

    var result = saga.retry(orderId, "ops-anna");

    assertThat(result.resent()).isFalse();
    assertThat(
            jdbc.sql("SELECT action FROM saga_audit WHERE order_id = :id")
                .param("id", orderId)
                .query(String.class)
                .single())
        .isEqualTo("RETRY_REFUSED");
  }
}
