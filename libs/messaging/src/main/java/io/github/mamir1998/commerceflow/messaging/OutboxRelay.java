package io.github.mamir1998.commerceflow.messaging;

import io.github.mamir1998.commerceflow.contracts.events.EnvelopeCodec;
import io.github.mamir1998.commerceflow.contracts.events.EventEnvelope;
import io.github.mamir1998.commerceflow.contracts.events.Headers;
import io.github.mamir1998.commerceflow.messaging.OutboxStore.ClaimedMessage;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.errors.AuthorizationException;
import org.apache.kafka.common.errors.InvalidTopicException;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.errors.SerializationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Publishes outbox rows to Kafka, at least once.
 *
 * <ol>
 *   <li><b>Claim</b> (short transaction): lease a batch of due rows with {@code SKIP LOCKED}, at
 *       most one per aggregate (see {@link OutboxStore#claim}).
 *   <li><b>Publish</b> (no transaction, no lock held): send every claimed message and wait for the
 *       broker acknowledgement ({@code acks=all}, idempotent producer).
 *   <li><b>Record</b> (one short transaction per message): mark it published, or schedule a retry
 *       with exponential backoff and jitter.
 * </ol>
 *
 * <p>Crash windows and their effects:
 *
 * <ul>
 *   <li>crash before or during publish: the row stays PENDING; the lease expires; another run
 *       publishes it. Nothing is lost.
 *   <li>crash after the broker ack, before the mark: the next run publishes the row again with the
 *       <em>same event id</em>, and consumers deduplicate it (inbox). This is the expected
 *       duplicate of at-least-once delivery.
 * </ul>
 *
 * <p>Broker-unavailable errors are retried indefinitely with backoff capped at {@code backoffMax},
 * so an outage of any length drains when the broker returns. Only non-retryable errors (message too
 * large, serialization, invalid topic, authorization) mark the row FAILED; FAILED rows block their
 * aggregate and are surfaced by the {@code outbox.failed} gauge.
 *
 * <p>Thread-safe: several relay instances (threads or replicas) may run concurrently.
 */
public class OutboxRelay {

  private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

  private final OutboxStore store;
  private final KafkaTemplate<String, byte[]> kafka;
  private final TransactionTemplate tx;
  private final EnvelopeCodec codec;
  private final OutboxProperties properties;
  private final Clock clock;
  private final String producerName;
  private final RelayFaultHook faultHook;
  private final TracePropagation tracing;
  private final Counter published;
  private final Counter failedAttempts;

  public OutboxRelay(
      OutboxStore store,
      KafkaTemplate<String, byte[]> kafka,
      TransactionTemplate tx,
      EnvelopeCodec codec,
      OutboxProperties properties,
      Clock clock,
      String producerName,
      RelayFaultHook faultHook,
      TracePropagation tracing,
      MeterRegistry meters) {
    this.store = store;
    this.kafka = kafka;
    this.tx = tx;
    this.codec = codec;
    this.properties = properties;
    this.clock = clock;
    this.producerName = producerName;
    this.faultHook = faultHook;
    this.tracing = tracing;
    this.published = meters.counter("outbox.published");
    this.failedAttempts = meters.counter("outbox.publish.failures");
  }

  /**
   * Runs one claim-publish-record cycle.
   *
   * @return number of messages claimed (0 means nothing was due)
   */
  public int relayOnce() {
    Instant now = now();
    List<ClaimedMessage> batch =
        tx.execute(
            status -> store.claim(now, now.plus(properties.lease()), properties.batchSize()));
    if (batch == null || batch.isEmpty()) {
      return 0;
    }

    List<CompletableFuture<SendResult<String, byte[]>>> sends = new ArrayList<>(batch.size());
    for (ClaimedMessage message : batch) {
      sends.add(send(message));
    }

    long deadline = System.nanoTime() + properties.sendTimeout().toNanos();
    for (int i = 0; i < batch.size(); i++) {
      ClaimedMessage message = batch.get(i);
      try {
        long remaining = Math.max(1, deadline - System.nanoTime());
        sends.get(i).get(remaining, TimeUnit.NANOSECONDS);
        faultHook.afterPublishBeforeMark(message.id());
        tx.executeWithoutResult(status -> store.markPublished(message.id(), now()));
        published.increment();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return batch.size();
      } catch (ExecutionException | TimeoutException | RuntimeException e) {
        handleFailure(message, e);
      }
    }
    return batch.size();
  }

  private CompletableFuture<SendResult<String, byte[]>> send(ClaimedMessage m) {
    try {
      EventEnvelope envelope =
          new EventEnvelope(
              m.id(),
              m.type(),
              m.schemaVersion(),
              m.createdAt(),
              producerName,
              m.aggregateType(),
              m.aggregateId(),
              m.aggregateVersion(),
              m.correlationId(),
              m.causationId(),
              codec.payloadTree(m.payloadJson()));
      ProducerRecord<String, byte[]> record =
          new ProducerRecord<>(m.topic(), m.key(), codec.encode(envelope));
      header(record, Headers.EVENT_ID, m.id().toString());
      header(record, Headers.EVENT_TYPE, m.type());
      header(record, Headers.SCHEMA_VERSION, Integer.toString(m.schemaVersion()));
      header(record, Headers.CORRELATION_ID, m.correlationId().toString());
      if (m.causationId() != null) {
        header(record, Headers.CAUSATION_ID, m.causationId().toString());
      }
      // Inside the writer's trace; the producer observation adds the traceparent header.
      return tracing.inParent(
          m.traceParent(), "outbox publish " + m.type(), () -> kafka.send(record));
    } catch (RuntimeException e) {
      // Local failure (e.g. envelope too large, producer closed); surfaced through the future.
      return CompletableFuture.failedFuture(e);
    }
  }

  private void handleFailure(ClaimedMessage message, Exception e) {
    Throwable cause = e instanceof ExecutionException && e.getCause() != null ? e.getCause() : e;
    boolean terminal = isNonRetryable(cause);
    Instant next = now().plus(backoff(message.attempts()));
    String error = cause.getClass().getSimpleName();
    failedAttempts.increment();
    try {
      tx.executeWithoutResult(status -> store.recordFailure(message.id(), next, error, terminal));
    } catch (RuntimeException dbDown) {
      // If even this fails, the lease expires and the message is retried later. Nothing is lost.
      log.warn("Could not record outbox failure for {}", message.id(), dbDown);
    }
    if (terminal) {
      log.error(
          "Outbox message {} ({}) failed permanently: {}; aggregate {} is blocked",
          message.id(),
          message.type(),
          error,
          message.aggregateId());
    } else {
      log.warn(
          "Outbox message {} not published (attempt {}): {}; retry at {}",
          message.id(),
          message.attempts(),
          error,
          next);
    }
  }

  static boolean isNonRetryable(Throwable t) {
    for (Throwable c = t; c != null; c = c.getCause()) {
      if (c instanceof RecordTooLargeException
          || c instanceof SerializationException
          || c instanceof InvalidTopicException
          || c instanceof AuthorizationException
          || c instanceof IllegalArgumentException) {
        return true;
      }
    }
    return false;
  }

  /** Exponential backoff with jitter: base * 2^(attempts-1), capped, then scaled by 0.5-1.0. */
  Duration backoff(int attempts) {
    long base = properties.backoffBase().toMillis();
    long cap = properties.backoffMax().toMillis();
    long exp = base << Math.min(Math.max(attempts - 1, 0), 20);
    long capped = Math.min(Math.max(exp, base), cap);
    double jitter = 0.5 + ThreadLocalRandom.current().nextDouble() * 0.5;
    return Duration.ofMillis(Math.max(1, (long) (capped * jitter)));
  }

  private Instant now() {
    return clock.instant().truncatedTo(ChronoUnit.MICROS);
  }

  private static void header(ProducerRecord<String, byte[]> record, String name, String value) {
    record.headers().add(name, value.getBytes(StandardCharsets.UTF_8));
  }
}
