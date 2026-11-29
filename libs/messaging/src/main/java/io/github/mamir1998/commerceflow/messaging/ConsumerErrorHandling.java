package io.github.mamir1998.commerceflow.messaging;

import io.github.mamir1998.commerceflow.contracts.events.PoisonMessageException;
import io.github.mamir1998.commerceflow.contracts.events.Topics;
import java.time.Duration;
import org.apache.kafka.common.TopicPartition;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer.HeaderNames.HeadersToAdd;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.BackOff;
import org.springframework.util.backoff.ExponentialBackOff;
import org.springframework.util.backoff.FixedBackOff;

/**
 * Error handling for Kafka consumers, by failure class:
 *
 * <table>
 *   <caption>Failure classes</caption>
 *   <tr><th>Failure</th><th>Handling</th></tr>
 *   <tr><td>{@link PoisonMessageException} (malformed, unknown type, newer version, invalid
 *       payload)</td><td>no retry; straight to {@code <topic>.dlq}</td></tr>
 *   <tr><td>database unavailable (no connection, resource failure, transient)</td><td>retry
 *       every {@link #INFRASTRUCTURE_RETRY_INTERVAL} <em>indefinitely</em>: the partition waits,
 *       healthy commands are never dead-lettered because PostgreSQL was down</td></tr>
 *   <tr><td>anything else (unexpected bug)</td><td>{@link #MAX_RETRIES} quick retries with
 *       exponential backoff, then DLQ</td></tr>
 * </table>
 *
 * <p>The dead-letter record keeps the key and value bytes and gets Spring Kafka's diagnostic
 * headers (original topic/partition/offset, exception class and message), but not the stack trace.
 * Our exception messages never contain payload content. Publishing waits for the broker
 * acknowledgement; only then does the offset move past the poison record. Retry pauses are far
 * below {@code max.poll.interval.ms}, so retrying never triggers a consumer-group rebalance.
 */
public final class ConsumerErrorHandling {

  public static final int MAX_RETRIES = 3;
  public static final Duration INFRASTRUCTURE_RETRY_INTERVAL = Duration.ofSeconds(5);

  private ConsumerErrorHandling() {}

  /**
   * @param meters counts every dead-lettered record as {@code messaging.dead.lettered{topic}} (the
   *     source topic: a small, fixed set)
   */
  public static DefaultErrorHandler deadLetteringErrorHandler(
      KafkaOperations<?, ?> kafka, io.micrometer.core.instrument.MeterRegistry meters) {
    DeadLetterPublishingRecoverer recoverer =
        new DeadLetterPublishingRecoverer(
            kafka,
            // Partition -1: let the producer choose (DLQ topics have a single partition).
            (record, ex) -> new TopicPartition(record.topic() + Topics.DLQ_SUFFIX, -1));
    recoverer.setFailIfSendResultIsError(true);
    recoverer.setWaitForSendResultTimeout(Duration.ofSeconds(10));
    recoverer.excludeHeader(HeadersToAdd.EX_STACKTRACE);

    ExponentialBackOff quick = new ExponentialBackOff(200, 2.0);
    quick.setMaxInterval(2_000);
    quick.setMaxAttempts(MAX_RETRIES);
    BackOff patient =
        new FixedBackOff(INFRASTRUCTURE_RETRY_INTERVAL.toMillis(), FixedBackOff.UNLIMITED_ATTEMPTS);

    org.springframework.kafka.listener.ConsumerRecordRecoverer counted =
        (record, ex) -> {
          recoverer.accept(record, ex);
          // Only after the DLQ publish succeeded (accept throws otherwise).
          meters.counter("messaging.dead.lettered", "topic", record.topic()).increment();
        };
    DefaultErrorHandler handler = new DefaultErrorHandler(counted, quick);
    handler.addNotRetryableExceptions(PoisonMessageException.class);
    handler.setBackOffFunction((record, ex) -> isInfrastructureOutage(ex) ? patient : null);
    handler.setCommitRecovered(true);
    return handler;
  }

  static boolean isInfrastructureOutage(Throwable t) {
    for (Throwable c = t; c != null; c = c.getCause()) {
      if (c instanceof CannotGetJdbcConnectionException
          || c instanceof DataAccessResourceFailureException
          || c instanceof TransientDataAccessException) {
        return true;
      }
    }
    return false;
  }
}
