package io.github.mamir1998.commerceflow.order.application.saga;

import io.github.mamir1998.commerceflow.contracts.events.EnvelopeCodec;
import io.github.mamir1998.commerceflow.contracts.events.EventEnvelope;
import io.github.mamir1998.commerceflow.contracts.events.MessageType;
import io.github.mamir1998.commerceflow.contracts.events.PoisonMessageException;
import io.github.mamir1998.commerceflow.contracts.events.Topics;
import io.github.mamir1998.commerceflow.messaging.InboxStore;
import io.github.mamir1998.commerceflow.messaging.OutboxWriter;
import io.github.mamir1998.commerceflow.order.application.IdGenerator;
import io.github.mamir1998.commerceflow.order.application.saga.CheckoutSaga.Decision;
import io.github.mamir1998.commerceflow.order.application.saga.CheckoutSaga.SagaState;
import io.github.mamir1998.commerceflow.order.application.saga.SagaRepository.SagaRecord;
import io.github.mamir1998.commerceflow.order.domain.OrderState;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.EnumSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Runs the checkout saga. Every path (incoming fact, deadline, operator retry) does the same in one
 * transaction: lock the order row, decide with {@link CheckoutSaga}, persist the next state, write
 * the resulting commands and facts to the outbox. The order row lock serializes all writers of one
 * saga, so its messages leave in the order they were decided.
 */
@Service
public class SagaCoordinator {

  public static final String CONSUMER = "order-saga";
  static final Set<OrderState> RUNNING =
      EnumSet.of(
          OrderState.RESERVING,
          OrderState.AUTHORIZING,
          OrderState.COMMITTING_STOCK,
          OrderState.CAPTURING,
          OrderState.COMPENSATING);
  private static final Logger log = LoggerFactory.getLogger(SagaCoordinator.class);

  private final SagaRepository sagas;
  private final SagaMessages messages;
  private final OutboxWriter outbox;
  private final InboxStore inbox;
  private final EnvelopeCodec codec;
  private final TransactionTemplate tx;
  private final SagaProperties properties;
  private final Clock clock;
  private final IdGenerator ids;
  private final MeterRegistry meters;

  public SagaCoordinator(
      SagaRepository sagas,
      SagaMessages messages,
      OutboxWriter outbox,
      InboxStore inbox,
      EnvelopeCodec codec,
      TransactionTemplate tx,
      SagaProperties properties,
      Clock clock,
      IdGenerator ids,
      MeterRegistry meters) {
    this.sagas = sagas;
    this.messages = messages;
    this.outbox = outbox;
    this.inbox = inbox;
    this.codec = codec;
    this.tx = tx;
    this.properties = properties;
    this.clock = clock;
    this.ids = ids;
    this.meters = meters;
  }

  /**
   * Applies an inventory or payment fact to its order's saga.
   *
   * @return false if it was a duplicate delivery
   * @throws PoisonMessageException if it is not an inventory or payment fact
   */
  public boolean onFact(EventEnvelope envelope) {
    MessageType type =
        MessageType.byName(envelope.eventType())
            .filter(
                t ->
                    t.topic().equals(Topics.INVENTORY_EVENTS)
                        || t.topic().equals(Topics.PAYMENT_EVENTS))
            .orElseThrow(
                () ->
                    new PoisonMessageException(
                        PoisonMessageException.Reason.UNKNOWN_TYPE,
                        "not a saga fact: " + envelope.eventType()));
    Record fact = codec.payload(envelope, type.payloadClass());

    Boolean processed =
        tx.execute(
            status -> {
              Instant now = now();
              if (!inbox.firstDelivery(CONSUMER, envelope.eventId(), now)) {
                return false;
              }
              Optional<SagaRecord> record = sagas.lock(envelope.aggregateId());
              if (record.isEmpty()) {
                ignored("UNKNOWN_ORDER", envelope);
                return true;
              }
              Decision decision = CheckoutSaga.onEvent(record.get().saga(), fact, ids::newId);
              if (!decision.applied()) {
                ignored(decision.note(), envelope);
                return true;
              }
              apply(record.get(), decision, Optional.of(envelope.eventId()), now);
              return true;
            });
    if (!Boolean.TRUE.equals(processed)) {
      meters.counter("inbox.duplicates", "consumer", CONSUMER).increment();
      return false;
    }
    return true;
  }

  /**
   * Handles overdue saga steps (backstop for lost messages), one order per transaction, at most
   * {@code deadline-batch} per call. Safe on several instances: the order row lock serializes them
   * and the deadline is re-checked under the lock.
   *
   * @return number of sagas acted on
   */
  public int processDeadlines() {
    Instant now = now();
    int acted = 0;
    for (UUID orderId : tx.execute(s -> sagas.overdue(now, properties.deadlineBatch()))) {
      Boolean done =
          tx.execute(
              s ->
                  sagas
                      .lock(orderId)
                      .filter(r -> RUNNING.contains(r.saga().state()))
                      .filter(r -> r.stepDeadlineAt().map(d -> !d.isAfter(now)).orElse(false))
                      .map(
                          r -> {
                            Decision d = CheckoutSaga.onDeadline(r.saga(), budgetFor(r.saga()));
                            if (!d.applied()) {
                              return false;
                            }
                            meters
                                .counter("saga.deadlines", "state", r.saga().state().name())
                                .increment();
                            apply(r, d, Optional.empty(), now);
                            return true;
                          })
                      .orElse(false));
      if (Boolean.TRUE.equals(done)) {
        acted++;
      }
    }
    return acted;
  }

  /** Outcome of an operator retry. */
  public record RetryResult(boolean resent, String detail) {}

  /**
   * Operator action: re-sends the commands of the step the saga is waiting for, with the same
   * operation ids (so receivers treat them as duplicates of the original requests). It never edits
   * state arbitrarily. Every request is audited, including refused ones.
   */
  public RetryResult retry(UUID orderId, String actor) {
    return tx.execute(
        s -> {
          Instant now = now();
          Optional<SagaRecord> record = sagas.lock(orderId);
          if (record.isEmpty()) {
            return new RetryResult(false, "unknown order");
          }
          SagaRecord r = record.get();
          var steps = CheckoutSaga.currentSteps(r.saga());
          if (steps.isEmpty()) {
            sagas.audit(
                orderId,
                actor,
                "RETRY_REFUSED",
                "not waiting (state " + r.saga().state() + ")",
                now);
            return new RetryResult(
                false, "saga is not waiting for a step in state " + r.saga().state());
          }
          messages
              .build(
                  steps,
                  r.order(),
                  r.saga(),
                  r.reservationExpiresAt(),
                  r.order().version(),
                  Optional.empty(),
                  now)
              .forEach(outbox::write);
          sagas.audit(orderId, actor, "RETRY", "re-sent " + steps, now);
          log.info("Operator {} re-sent {} for order {}", actor, steps, orderId);
          return new RetryResult(true, "re-sent " + steps);
        });
  }

  private int budgetFor(SagaState s) {
    SagaProperties.Budget b = properties.budget();
    return switch (s.state()) {
      case RESERVING -> b.reserving();
      case AUTHORIZING -> b.authorizing();
      case COMMITTING_STOCK -> b.committing();
      case CAPTURING -> b.capturing();
      default -> b.compensating();
    };
  }

  /** Persists a decision and emits its steps. Caller holds the order row lock (same tx). */
  void apply(SagaRecord record, Decision decision, Optional<UUID> causationId, Instant now) {
    SagaState next = decision.next().orElseThrow();
    Optional<Instant> deadline =
        RUNNING.contains(next.state())
            ? Optional.of(now.plus(properties.timeoutAfter(next.stepAttempts())))
            : Optional.empty();
    long version = sagas.save(record.order().id(), next, deadline, causationId, now);
    messages
        .build(
            decision.steps(),
            record.order(),
            next,
            record.reservationExpiresAt(),
            version,
            causationId,
            now)
        .forEach(outbox::write);
    meters.counter("saga.transitions", "to", next.state().name()).increment();
    log.info(
        "Order {} saga {} -> {} ({}), emitted {}",
        record.order().id(),
        record.saga().state(),
        next.state(),
        decision.note(),
        decision.steps());
  }

  private void ignored(String reason, EventEnvelope envelope) {
    meters.counter("saga.events.ignored", "reason", reason.replaceAll("[^A-Z_]", "")).increment();
    log.info(
        "Ignored {} {} for order {}: {}",
        envelope.eventType(),
        envelope.eventId(),
        envelope.aggregateId(),
        reason);
  }

  Instant now() {
    return clock.instant().truncatedTo(ChronoUnit.MICROS);
  }
}
