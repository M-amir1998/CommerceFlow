package io.github.mamir1998.commerceflow.notification.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.mamir1998.commerceflow.contracts.events.EnvelopeCodec;
import io.github.mamir1998.commerceflow.contracts.events.EventEnvelope;
import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages;
import io.github.mamir1998.commerceflow.contracts.events.OrderMessages.Line;
import io.github.mamir1998.commerceflow.contracts.events.OrderMessages.OrderConfirmed;
import io.github.mamir1998.commerceflow.contracts.events.OrderMessages.OrderFailed;
import io.github.mamir1998.commerceflow.contracts.events.OrderMessages.OrderNeedsReview;
import io.github.mamir1998.commerceflow.contracts.events.OrderMessages.OrderPlaced;
import io.github.mamir1998.commerceflow.contracts.events.PoisonMessageException;
import io.github.mamir1998.commerceflow.notification.application.NotificationService.NotificationView;
import io.github.mamir1998.commerceflow.notification.support.PostgresIntegrationTest;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class NotificationServiceIT extends PostgresIntegrationTest {

  @Autowired NotificationService service;
  private final EnvelopeCodec codec = new EnvelopeCodec();

  @BeforeEach
  void setUp() {
    reset();
  }

  private EventEnvelope fact(Record payload, UUID orderId) {
    return codec.wrap(
        payload,
        "order-service",
        "Order",
        orderId,
        5,
        orderId,
        UUID.randomUUID(),
        UUID.randomUUID(),
        clock.instant());
  }

  private long count(String where, UUID orderId) {
    return jdbc.sql("SELECT count(*) FROM notification WHERE order_id = :o AND " + where)
        .param("o", orderId)
        .query(Long.class)
        .single();
  }

  @Test
  void confirmedOrderIsRecordedOnceAndDeliveredToASyntheticAddress() {
    UUID orderId = UUID.randomUUID();
    EventEnvelope confirmed = fact(new OrderConfirmed(orderId, "alice", 2598, "EUR"), orderId);

    assertThat(service.onOrderEvent(confirmed)).isTrue();
    assertThat(service.onOrderEvent(confirmed)).as("same event redelivered").isFalse();
    assertThat(service.deliverDue(10)).isEqualTo(1);

    List<NotificationView> views = service.forOrder(orderId);
    assertThat(views).hasSize(1);
    NotificationView v = views.get(0);
    assertThat(v.kind()).isEqualTo("ORDER_CONFIRMED");
    assertThat(v.status()).isEqualTo("SENT");
    assertThat(v.recipient()).matches("customer-[0-9a-f]{12}@example\\.invalid");
    assertThat(v.recipient()).doesNotContain("alice");
    assertThat(sink.delivered()).containsExactly(v.id() + "|" + v.recipient());
    assertThat(service.deliverDue(10)).as("nothing left to send").isZero();
  }

  @Test
  void republishedFactWithANewEventIdDoesNotCreateASecondNotification() {
    UUID orderId = UUID.randomUUID();
    OrderConfirmed payload = new OrderConfirmed(orderId, "bob", 1000, "EUR");

    assertThat(service.onOrderEvent(fact(payload, orderId))).isTrue();
    assertThat(service.onOrderEvent(fact(payload, orderId))).isFalse();

    assertThat(count("true", orderId)).isEqualTo(1);
  }

  @Test
  void failureAndReviewGoToOperationsAndOtherOrderFactsAreIgnored() {
    UUID failed = UUID.randomUUID();
    UUID review = UUID.randomUUID();
    UUID placed = UUID.randomUUID();

    assertThat(service.onOrderEvent(fact(new OrderFailed(failed, "PAYMENT_DECLINED"), failed)))
        .isTrue();
    assertThat(service.onOrderEvent(fact(new OrderNeedsReview(review, "PAYMENT_UNKNOWN"), review)))
        .isTrue();
    assertThat(
            service.onOrderEvent(
                fact(
                    new OrderPlaced(placed, List.of(new Line("SKU-1", 1, 100)), 100, "EUR"),
                    placed)))
        .isFalse();

    assertThat(service.forOrder(failed).get(0).recipient()).isEqualTo("operations@example.invalid");
    assertThat(service.forOrder(review).get(0).kind()).isEqualTo("ORDER_NEEDS_REVIEW");
    assertThat(service.forOrder(placed)).isEmpty();
    assertThat(jdbc.sql("SELECT count(*) FROM inbox_message").query(Long.class).single())
        .as("ignored facts are still acknowledged once")
        .isEqualTo(3);
  }

  @Test
  void aFactFromAnotherTopicIsPoison() {
    UUID id = UUID.randomUUID();
    EventEnvelope wrongTopic =
        codec.wrap(
            new InventoryMessages.ReleaseInventory(id),
            "order-service",
            "Order",
            id,
            1,
            id,
            null,
            UUID.randomUUID(),
            clock.instant());

    assertThatThrownBy(() -> service.onOrderEvent(wrongTopic))
        .isInstanceOf(PoisonMessageException.class);
  }

  @Test
  void sinkOutageIsRetriedWithBackoffUntilDelivered() {
    UUID orderId = UUID.randomUUID();
    service.onOrderEvent(fact(new OrderConfirmed(orderId, "carol", 500, "EUR"), orderId));
    sink.failNext(2);

    assertThat(service.deliverDue(10)).isEqualTo(1);
    assertThat(service.deliverDue(10)).as("backoff: not due yet").isZero();
    clock.advance(Duration.ofSeconds(1));
    assertThat(service.deliverDue(10)).isEqualTo(1);
    clock.advance(Duration.ofSeconds(2));
    assertThat(service.deliverDue(10)).isEqualTo(1);

    NotificationView v = service.forOrder(orderId).get(0);
    assertThat(v.status()).isEqualTo("SENT");
    assertThat(v.attempts()).isEqualTo(3);
    assertThat(sink.delivered()).hasSize(1);
  }

  @Test
  void persistentSinkFailureEndsInFailedAfterMaxAttempts() {
    UUID orderId = UUID.randomUUID();
    service.onOrderEvent(fact(new OrderConfirmed(orderId, "dave", 500, "EUR"), orderId));
    sink.failNext(100);

    for (int i = 0; i < 5; i++) {
      service.deliverDue(10);
      clock.advance(Duration.ofMinutes(5));
    }

    NotificationView v = service.forOrder(orderId).get(0);
    assertThat(v.status()).isEqualTo("FAILED");
    assertThat(v.attempts()).as("max-attempts is 3 in the it profile").isEqualTo(3);
    assertThat(v.lastError()).isEqualTo("IllegalStateException");
    assertThat(sink.delivered()).isEmpty();
  }

  @Test
  void anExpiredLeaseIsReclaimedAfterACrashMidDelivery() {
    UUID orderId = UUID.randomUUID();
    service.onOrderEvent(fact(new OrderConfirmed(orderId, "erin", 500, "EUR"), orderId));
    // Simulate a worker that claimed the row and died before marking it.
    jdbc.sql("UPDATE notification SET attempts = 1, lease_until = :lease WHERE order_id = :o")
        .param("lease", clock.instant().plusSeconds(30).atOffset(java.time.ZoneOffset.UTC))
        .param("o", orderId)
        .update();

    assertThat(service.deliverDue(10)).as("leased by the crashed worker").isZero();
    clock.advance(Duration.ofSeconds(31));
    assertThat(service.deliverDue(10)).isEqualTo(1);
    assertThat(service.forOrder(orderId).get(0).status()).isEqualTo("SENT");
  }
}
