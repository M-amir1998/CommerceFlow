package io.github.mamir1998.commerceflow.notification.application;

import io.github.mamir1998.commerceflow.contracts.events.EnvelopeCodec;
import io.github.mamir1998.commerceflow.contracts.events.EventEnvelope;
import io.github.mamir1998.commerceflow.contracts.events.MessageType;
import io.github.mamir1998.commerceflow.contracts.events.OrderMessages.OrderConfirmed;
import io.github.mamir1998.commerceflow.contracts.events.OrderMessages.OrderFailed;
import io.github.mamir1998.commerceflow.contracts.events.OrderMessages.OrderNeedsReview;
import io.github.mamir1998.commerceflow.contracts.events.PoisonMessageException;
import io.github.mamir1998.commerceflow.contracts.events.Topics;
import io.github.mamir1998.commerceflow.messaging.InboxStore;
import io.github.mamir1998.commerceflow.notification.domain.NotificationKind;
import io.github.mamir1998.commerceflow.notification.domain.Recipients;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Turns terminal order facts into notifications and delivers them to the sink.
 *
 * <ul>
 *   <li><b>Record</b> (one transaction with the inbox insert): one notification per order and kind
 *       ({@code notification_key} unique), so neither a redelivered event nor a re-published event
 *       with a new id creates a second notification.
 *   <li><b>Deliver</b> (separate worker): claim due PENDING notifications ({@code SKIP LOCKED}),
 *       call the sink, mark SENT; on failure retry with backoff; after {@code max-attempts} mark
 *       FAILED (counted, alertable). Delivery is at-least-once: a crash between the sink call and
 *       the mark sends again, and the stable notification id lets a real sink deduplicate.
 * </ul>
 *
 * Notifications never influence orders: this worker has its own database and publishes nothing.
 */
@Service
public class NotificationService {

  public static final String CONSUMER = "notification-worker";
  private static final Logger log = LoggerFactory.getLogger(NotificationService.class);

  private final NotificationRepository repository;
  private final NotificationSink sink;
  private final InboxStore inbox;
  private final EnvelopeCodec codec;
  private final TransactionTemplate tx;
  private final Clock clock;
  private final MeterRegistry meters;
  private final int maxAttempts;
  private final Duration lease;
  private final Duration backoffBase;
  private final Duration backoffMax;

  public NotificationService(
      NotificationRepository repository,
      NotificationSink sink,
      InboxStore inbox,
      EnvelopeCodec codec,
      TransactionTemplate tx,
      Clock clock,
      MeterRegistry meters,
      @Value("${commerceflow.notifications.max-attempts:5}") int maxAttempts,
      @Value("${commerceflow.notifications.lease:PT30S}") Duration lease,
      @Value("${commerceflow.notifications.backoff-base:PT1S}") Duration backoffBase,
      @Value("${commerceflow.notifications.backoff-max:PT60S}") Duration backoffMax) {
    this.repository = repository;
    this.sink = sink;
    this.inbox = inbox;
    this.codec = codec;
    this.tx = tx;
    this.clock = clock;
    this.meters = meters;
    this.maxAttempts = maxAttempts;
    this.lease = lease;
    this.backoffBase = backoffBase;
    this.backoffMax = backoffMax;
  }

  /**
   * Records a notification for a terminal order fact. Other order facts (placed, reserving, ...)
   * are valid messages this worker does not act on: they are acknowledged, counted and skipped.
   *
   * @return true if a notification was recorded by this call
   */
  public boolean onOrderEvent(EventEnvelope envelope) {
    MessageType type =
        MessageType.byName(envelope.eventType())
            .filter(t -> t.topic().equals(Topics.ORDER_EVENTS))
            .orElseThrow(
                () ->
                    new PoisonMessageException(
                        PoisonMessageException.Reason.UNKNOWN_TYPE,
                        "not an order fact: " + envelope.eventType()));
    Record fact = codec.payload(envelope, type.payloadClass());
    NewNotification notification = toNotification(fact, envelope.eventId());
    Boolean recorded =
        tx.execute(
            s -> {
              Instant now = now();
              if (!inbox.firstDelivery(CONSUMER, envelope.eventId(), now)) {
                meters.counter("inbox.duplicates", "consumer", CONSUMER).increment();
                return false;
              }
              if (notification == null) {
                meters.counter("notifications.ignored", "type", type.typeName()).increment();
                return false;
              }
              boolean inserted = repository.insertIfAbsent(notification, now);
              if (!inserted) {
                meters.counter("notifications.duplicates", "kind", notification.kind()).increment();
              }
              return inserted;
            });
    return Boolean.TRUE.equals(recorded);
  }

  private static NewNotification toNotification(Record fact, UUID eventId) {
    return switch (fact) {
      case OrderConfirmed c ->
          new NewNotification(
              NotificationKind.ORDER_CONFIRMED.keyFor(c.orderId()),
              c.orderId(),
              NotificationKind.ORDER_CONFIRMED.name(),
              Recipients.forCustomer(c.customerRef()),
              "Your order "
                  + c.orderId()
                  + " is confirmed. Total "
                  + c.totalMinor()
                  + " "
                  + c.currency()
                  + " (minor units).",
              eventId);
      case OrderFailed f ->
          new NewNotification(
              NotificationKind.ORDER_FAILED.keyFor(f.orderId()),
              f.orderId(),
              NotificationKind.ORDER_FAILED.name(),
              NotificationKind.OPERATIONS_RECIPIENT,
              "Order " + f.orderId() + " failed: " + truncate(f.reason(), 200),
              eventId);
      case OrderNeedsReview r ->
          new NewNotification(
              NotificationKind.ORDER_NEEDS_REVIEW.keyFor(r.orderId()),
              r.orderId(),
              NotificationKind.ORDER_NEEDS_REVIEW.name(),
              NotificationKind.OPERATIONS_RECIPIENT,
              "Order " + r.orderId() + " needs manual review: " + truncate(r.reason(), 200),
              eventId);
      default -> null;
    };
  }

  /**
   * Delivers due notifications.
   *
   * @return number of notifications attempted
   */
  public int deliverDue(int limit) {
    Instant now = now();
    List<PendingNotification> due =
        tx.execute(s -> repository.claimDue(now, now.plus(lease), limit));
    if (due == null) {
      return 0;
    }
    for (PendingNotification n : due) {
      try {
        sink.send(n.id(), n.recipient(), n.body());
        tx.executeWithoutResult(s -> repository.markSent(n.id(), now()));
        meters.counter("notifications.sent", "kind", n.kind()).increment();
      } catch (RuntimeException e) {
        boolean terminal = n.attempts() >= maxAttempts;
        Instant next = now().plus(backoff(n.attempts()));
        String error = e.getClass().getSimpleName();
        tx.executeWithoutResult(s -> repository.recordFailure(n.id(), next, error, terminal));
        meters
            .counter(
                "notifications.failures", "kind", n.kind(), "final", Boolean.toString(terminal))
            .increment();
        log.warn(
            "Notification {} not delivered (attempt {}{}): {}",
            n.id(),
            n.attempts(),
            terminal ? ", giving up" : "",
            error);
      }
    }
    return due.size();
  }

  private Duration backoff(int attempts) {
    Duration d = backoffBase.multipliedBy(1L << Math.min(Math.max(attempts - 1, 0), 16));
    return d.compareTo(backoffMax) > 0 ? backoffMax : d;
  }

  /** Read model for the operator API. */
  public List<NotificationView> forOrder(UUID orderId) {
    return repository.findByOrder(orderId);
  }

  private static String truncate(String s, int max) {
    return s.length() <= max ? s : s.substring(0, max);
  }

  private Instant now() {
    return clock.instant().truncatedTo(ChronoUnit.MICROS);
  }

  public record NewNotification(
      String key, UUID orderId, String kind, String recipient, String body, UUID sourceEventId) {}

  public record PendingNotification(
      UUID id, String kind, String recipient, String body, int attempts) {}

  public record NotificationView(
      UUID id,
      UUID orderId,
      String kind,
      String recipient,
      String status,
      int attempts,
      String lastError,
      Instant createdAt,
      Instant sentAt) {}
}
