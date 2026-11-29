package io.github.mamir1998.commerceflow.inventory.application;

import io.github.mamir1998.commerceflow.contracts.events.EnvelopeCodec;
import io.github.mamir1998.commerceflow.contracts.events.EventEnvelope;
import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages;
import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.CommitInventory;
import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.InventoryCommandRejected;
import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.InventoryCommitted;
import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.InventoryReleased;
import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.InventoryReservationRejected;
import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.InventoryReserved;
import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.InventoryReversed;
import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.ReleaseInventory;
import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.ReserveInventory;
import io.github.mamir1998.commerceflow.contracts.events.InventoryMessages.ReverseInventory;
import io.github.mamir1998.commerceflow.contracts.events.MessageType;
import io.github.mamir1998.commerceflow.contracts.events.PoisonMessageException;
import io.github.mamir1998.commerceflow.contracts.events.Topics;
import io.github.mamir1998.commerceflow.inventory.domain.DomainValidationException;
import io.github.mamir1998.commerceflow.inventory.domain.ReservationLine;
import io.github.mamir1998.commerceflow.inventory.domain.ReservationRequest;
import io.github.mamir1998.commerceflow.inventory.domain.Sku;
import io.github.mamir1998.commerceflow.messaging.InboxStore;
import io.github.mamir1998.commerceflow.messaging.OutboxMessage;
import io.github.mamir1998.commerceflow.messaging.OutboxWriter;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Executes inventory commands received over Kafka, exactly once in effect.
 *
 * <p>One transaction (wrapped in the lock-conflict retry) contains:
 *
 * <ol>
 *   <li>the inbox insert for {@code (inventory-service, eventId)}: a redelivered message stops
 *       here;
 *   <li>the business command, itself idempotent by order id (a re-sent command with a new event id
 *       gets the stored answer);
 *   <li>the reply fact, written to the outbox with {@code causationId = eventId}.
 * </ol>
 *
 * Either all three commit or none does. The Kafka offset is acknowledged only afterwards, so a
 * crash in between causes a redelivery that the inbox absorbs.
 *
 * <p>Late or invalid commands (deadline passed, malformed SKU) are answered with a rejection fact
 * instead of being dead-lettered: the saga must always hear back, and the answer is stable on every
 * retry. Only messages that cannot be understood at all are poison.
 */
@Service
public class InventoryCommandHandler {

  public static final String CONSUMER = "inventory-service";

  private final InventoryService inventory;
  private final InboxStore inbox;
  private final OutboxWriter outbox;
  private final EnvelopeCodec codec;
  private final TransactionTemplate tx;
  private final TransientRetry retry;
  private final IdGenerator ids;
  private final Counter duplicates;

  public InventoryCommandHandler(
      InventoryService inventory,
      InboxStore inbox,
      OutboxWriter outbox,
      EnvelopeCodec codec,
      TransactionTemplate tx,
      TransientRetry retry,
      IdGenerator ids,
      MeterRegistry meters) {
    this.inventory = inventory;
    this.inbox = inbox;
    this.outbox = outbox;
    this.codec = codec;
    this.tx = tx;
    this.retry = retry;
    this.ids = ids;
    this.duplicates = meters.counter("inbox.duplicates", "consumer", CONSUMER);
  }

  /**
   * @return true if the command was processed now, false if it was a duplicate delivery
   * @throws PoisonMessageException if the message is not a valid inventory command
   */
  public boolean handle(EventEnvelope envelope) {
    MessageType type =
        MessageType.byName(envelope.eventType())
            .filter(t -> t.topic().equals(Topics.INVENTORY_COMMANDS))
            .orElseThrow(
                () ->
                    new PoisonMessageException(
                        PoisonMessageException.Reason.UNKNOWN_TYPE,
                        "not an inventory command: " + envelope.eventType()));
    Record command = codec.payload(envelope, type.payloadClass());

    Boolean processed =
        retry.run(
            "command",
            () ->
                tx.execute(
                    status -> {
                      Instant now = inventory.now();
                      if (!inbox.firstDelivery(CONSUMER, envelope.eventId(), now)) {
                        return false;
                      }
                      Reply reply = execute(command, now);
                      outbox.write(replyMessage(reply, envelope, now));
                      return true;
                    }));
    if (!Boolean.TRUE.equals(processed)) {
      duplicates.increment();
      return false;
    }
    return true;
  }

  private record Reply(UUID orderId, long aggregateVersion, Record fact) {}

  private Reply execute(Record command, Instant now) {
    return switch (command) {
      case ReserveInventory c -> reserve(c, now);
      case CommitInventory c -> {
        ReservationResult r = inventory.commitInTransaction(c.orderId(), now);
        yield reply(
            c.orderId(),
            r,
            switch (r.outcome()) {
              case COMMITTED -> new InventoryCommitted(c.orderId());
              case EXPIRED -> new InventoryCommandRejected(c.orderId(), "COMMIT", "EXPIRED");
              case NOT_FOUND -> new InventoryCommandRejected(c.orderId(), "COMMIT", "NOT_FOUND");
              default -> new InventoryCommandRejected(c.orderId(), "COMMIT", "NOT_ALLOWED");
            });
      }
      case ReleaseInventory c -> {
        ReservationResult r = inventory.releaseInTransaction(c.orderId(), now);
        yield reply(
            c.orderId(),
            r,
            switch (r.outcome()) {
              // Nothing is held any more in each of these states: the release goal is met.
              case RELEASED, EXPIRED, REJECTED -> new InventoryReleased(c.orderId());
              default -> new InventoryCommandRejected(c.orderId(), "RELEASE", "NOT_ALLOWED");
            });
      }
      case ReverseInventory c -> {
        ReservationResult r = inventory.reverseInTransaction(c.orderId(), now);
        yield reply(
            c.orderId(),
            r,
            switch (r.outcome()) {
              case REVERSED -> new InventoryReversed(c.orderId());
              case NOT_FOUND -> new InventoryCommandRejected(c.orderId(), "REVERSE", "NOT_FOUND");
              default -> new InventoryCommandRejected(c.orderId(), "REVERSE", "NOT_ALLOWED");
            });
      }
      default -> throw new IllegalStateException("Unhandled command " + command.getClass());
    };
  }

  private Reply reserve(ReserveInventory c, Instant now) {
    Optional<String> deadline = inventory.deadlineProblem(c.expiresAt(), now);
    if (deadline.isPresent()) {
      String reason = c.expiresAt().isAfter(now) ? "DEADLINE_TOO_FAR" : "DEADLINE_PASSED";
      return new Reply(c.orderId(), 0, new InventoryReservationRejected(c.orderId(), reason));
    }
    ReservationRequest request;
    try {
      List<ReservationLine> lines = c.lines().stream().map(InventoryCommandHandler::line).toList();
      request = ReservationRequest.normalize(c.orderId(), lines, c.expiresAt());
    } catch (DomainValidationException invalid) {
      return new Reply(
          c.orderId(), 0, new InventoryReservationRejected(c.orderId(), "INVALID_REQUEST"));
    }
    ReservationResult r = inventory.reserveInTransaction(request, now);
    Record fact =
        switch (r.outcome()) {
          case REJECTED ->
              new InventoryReservationRejected(
                  c.orderId(), r.reservation().rejectReason().map(Enum::name).orElse("REJECTED"));
          case CONFLICT -> new InventoryReservationRejected(c.orderId(), "CONFLICT");
          case RELEASED ->
              r.reservation().isTombstone()
                  ? new InventoryReservationRejected(c.orderId(), "ALREADY_RELEASED")
                  : new InventoryReserved(c.orderId(), r.reservation().id());
          // RESERVED now, or a replay of a reservation that went on to later states.
          default -> new InventoryReserved(c.orderId(), r.reservation().id());
        };
    return reply(c.orderId(), r, fact);
  }

  private static Reply reply(UUID orderId, ReservationResult result, Record fact) {
    long version = result.reservation() == null ? 0 : result.reservation().version();
    return new Reply(orderId, version, fact);
  }

  private static ReservationLine line(InventoryMessages.Line l) {
    return new ReservationLine(Sku.of(l.sku()), l.quantity());
  }

  private OutboxMessage replyMessage(Reply reply, EventEnvelope cause, Instant now) {
    MessageType type = MessageType.of(reply.fact());
    return new OutboxMessage(
        ids.newId(),
        "Order",
        reply.orderId(),
        reply.aggregateVersion(),
        type.typeName(),
        MessageType.CURRENT_SCHEMA_VERSION,
        type.topic(),
        reply.orderId().toString(),
        reply.fact(),
        cause.correlationId(),
        Optional.of(cause.eventId()),
        now);
  }
}
