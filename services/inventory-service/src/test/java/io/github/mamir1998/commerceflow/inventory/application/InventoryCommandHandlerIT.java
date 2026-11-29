package io.github.mamir1998.commerceflow.inventory.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.mamir1998.commerceflow.contracts.events.EnvelopeCodec;
import io.github.mamir1998.commerceflow.contracts.events.EventEnvelope;
import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages;
import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.CommitInventory;
import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.InventoryReserved;
import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.ReleaseInventory;
import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.ReserveInventory;
import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.ReverseInventory;
import io.github.mamir1998.commerceflow.contracts.events.PoisonMessageException;
import io.github.mamir1998.commerceflow.inventory.domain.Sku;
import io.github.mamir1998.commerceflow.inventory.support.InventoryInvariants;
import io.github.mamir1998.commerceflow.inventory.support.PostgresIntegrationTest;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * The command handler without Kafka: inbox deduplication, business idempotency, reply facts in the
 * outbox (same transaction), and stable answers for late or invalid commands.
 */
class InventoryCommandHandlerIT extends PostgresIntegrationTest {

  private static final Sku DESK = Sku.of("DESK-9");

  @Autowired private InventoryCommandHandler handler;
  @Autowired private InventoryService inventory;
  private final EnvelopeCodec codec = new EnvelopeCodec();

  @BeforeEach
  void setUp() {
    resetDatabase();
    inventory.receive(DESK, 5, "initial");
  }

  @AfterEach
  void invariantsHold() {
    InventoryInvariants.assertAll(jdbc);
  }

  private EventEnvelope command(Record payload, UUID orderId) {
    return codec.wrap(
        payload,
        "order-service",
        "Order",
        orderId,
        1,
        orderId,
        null,
        UUID.randomUUID(),
        clock.instant());
  }

  private ReserveInventory reserve(UUID orderId, int qty, Duration ttl) {
    return new ReserveInventory(
        orderId, List.of(new InventoryMessages.Line("desk-9", qty)), clock.instant().plus(ttl));
  }

  private List<String> replies(UUID orderId) {
    return jdbc.sql("SELECT message_type FROM outbox_message WHERE aggregate_id = :id ORDER BY seq")
        .param("id", orderId)
        .query(String.class)
        .list();
  }

  @Test
  void reserveCommandHoldsStockAndWritesAReplyCausedByTheCommand() {
    UUID orderId = UUID.randomUUID();
    EventEnvelope cmd = command(reserve(orderId, 2, Duration.ofMinutes(10)), orderId);

    assertThat(handler.handle(cmd)).isTrue();

    assertThat(inventory.getStock(DESK).level().reserved()).isEqualTo(2);
    assertThat(replies(orderId)).containsExactly("InventoryReserved");
    UUID causation =
        jdbc.sql("SELECT causation_id FROM outbox_message WHERE aggregate_id = :id")
            .param("id", orderId)
            .query(UUID.class)
            .single();
    assertThat(causation).isEqualTo(cmd.eventId());
  }

  /** Redelivery of the same message (same event id): the inbox makes it a no-op. */
  @Test
  void duplicateDeliveryHasNoSecondEffectAndNoSecondReply() {
    UUID orderId = UUID.randomUUID();
    EventEnvelope cmd = command(reserve(orderId, 2, Duration.ofMinutes(10)), orderId);

    assertThat(handler.handle(cmd)).isTrue();
    assertThat(handler.handle(cmd)).isFalse();

    assertThat(inventory.getStock(DESK).level().reserved()).isEqualTo(2);
    assertThat(replies(orderId)).hasSize(1);
  }

  /**
   * The saga re-sends the command with a new event id (e.g. after its own timeout). The business
   * key (order id) makes it idempotent: same answer, no second hold.
   */
  @Test
  void resentCommandWithANewEventIdGetsTheSameAnswerWithoutASecondHold() {
    UUID orderId = UUID.randomUUID();
    handler.handle(command(reserve(orderId, 2, Duration.ofMinutes(10)), orderId));
    handler.handle(command(reserve(orderId, 2, Duration.ofMinutes(10)), orderId));

    assertThat(inventory.getStock(DESK).level().reserved()).isEqualTo(2);
    assertThat(replies(orderId)).containsExactly("InventoryReserved", "InventoryReserved");
  }

  @Test
  void lateAndInvalidCommandsAreAnsweredWithRejectionsNotDeadLettered() {
    UUID late = UUID.randomUUID();
    handler.handle(command(reserve(late, 1, Duration.ofMinutes(10)), late));
    UUID expired = UUID.randomUUID();
    EventEnvelope old =
        command(
            new ReserveInventory(
                expired,
                List.of(new InventoryMessages.Line("DESK-9", 1)),
                clock.instant().minusSeconds(1)),
            expired);
    UUID invalid = UUID.randomUUID();
    EventEnvelope badSku =
        command(
            new ReserveInventory(
                invalid,
                List.of(new InventoryMessages.Line("not a sku!", 1)),
                clock.instant().plusSeconds(60)),
            invalid);

    handler.handle(old);
    handler.handle(badSku);

    assertThat(payloadReason(expired)).isEqualTo("DEADLINE_PASSED");
    assertThat(payloadReason(invalid)).isEqualTo("INVALID_REQUEST");
    assertThat(inventory.findReservation(expired)).isEmpty();
  }

  @Test
  void lifecycleCommandsProduceTheMatchingFacts() {
    UUID orderId = UUID.randomUUID();
    handler.handle(command(reserve(orderId, 1, Duration.ofMinutes(10)), orderId));
    handler.handle(command(new CommitInventory(orderId), orderId));
    handler.handle(command(new ReleaseInventory(orderId), orderId));
    handler.handle(command(new ReverseInventory(orderId), orderId));

    assertThat(replies(orderId))
        .containsExactly(
            "InventoryReserved",
            "InventoryCommitted",
            "InventoryCommandRejected",
            "InventoryReversed");
    assertThat(inventory.getStock(DESK).level().onHand()).isEqualTo(5);
  }

  @Test
  void commitAfterTheDeadlineIsReportedAsExpired() {
    UUID orderId = UUID.randomUUID();
    handler.handle(command(reserve(orderId, 1, Duration.ofMinutes(5)), orderId));
    clock.advance(Duration.ofMinutes(6));

    handler.handle(command(new CommitInventory(orderId), orderId));

    assertThat(payloadReason(orderId)).isEqualTo("EXPIRED");
    assertThat(inventory.getStock(DESK).level().reserved()).isZero();
  }

  @Test
  void factsOnTheCommandTopicArePoison() {
    UUID orderId = UUID.randomUUID();
    EventEnvelope wrongKind = command(new InventoryReserved(orderId, UUID.randomUUID()), orderId);

    assertThatThrownBy(() -> handler.handle(wrongKind)).isInstanceOf(PoisonMessageException.class);
    assertThat(replies(orderId)).isEmpty();
  }

  private String payloadReason(UUID orderId) {
    return jdbc.sql(
            "SELECT payload->>'reason' FROM outbox_message WHERE aggregate_id = :id ORDER BY seq DESC LIMIT 1")
        .param("id", orderId)
        .query(String.class)
        .single();
  }
}
