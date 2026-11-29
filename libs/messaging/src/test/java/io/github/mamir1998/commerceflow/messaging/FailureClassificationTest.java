package io.github.mamir1998.commerceflow.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.ExecutionException;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.errors.TimeoutException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.kafka.listener.ListenerExecutionFailedException;

/** Which failures are retried, and how. Mistakes here lose or dead-letter healthy messages. */
class FailureClassificationTest {

  @Test
  void relayTreatsBrokerTroubleAsRetryableAndBadMessagesAsPermanent() {
    assertThat(OutboxRelay.isNonRetryable(new TimeoutException("broker down"))).isFalse();
    assertThat(OutboxRelay.isNonRetryable(new java.util.concurrent.TimeoutException())).isFalse();
    assertThat(
            OutboxRelay.isNonRetryable(new ExecutionException(new RecordTooLargeException("big"))))
        .isTrue();
    assertThat(OutboxRelay.isNonRetryable(new IllegalArgumentException("envelope too large")))
        .isTrue();
  }

  @Test
  void consumerRetriesDatabaseOutagesIndefinitelyButNotDataErrors() {
    assertThat(
            ConsumerErrorHandling.isInfrastructureOutage(
                new ListenerExecutionFailedException(
                    "x", new CannotGetJdbcConnectionException("db down"))))
        .isTrue();
    assertThat(
            ConsumerErrorHandling.isInfrastructureOutage(
                new PessimisticLockingFailureException("lock")))
        .isTrue();
    assertThat(
            ConsumerErrorHandling.isInfrastructureOutage(
                new DataIntegrityViolationException("bug")))
        .isFalse();
    assertThat(ConsumerErrorHandling.isInfrastructureOutage(new IllegalStateException("bug")))
        .isFalse();
  }
}
