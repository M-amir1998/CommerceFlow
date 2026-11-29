package io.github.mamir1998.commerceflow.messaging;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Outbox relay configuration, validated at startup.
 *
 * @param relayEnabled whether the scheduled relay runs (integration tests call it directly)
 * @param pollInterval pause between relay runs when there was nothing to do
 * @param batchSize maximum messages claimed per run
 * @param lease how long a claimed message is reserved for one relay instance; must exceed the send
 *     timeout so a healthy send never loses its lease
 * @param sendTimeout how long to wait for the broker acknowledgement of one batch
 * @param backoffBase first retry delay after a failed send; doubles per attempt
 * @param backoffMax cap on the retry delay. Broker outages are retried forever at this cap: a
 *     message is never abandoned just because Kafka was down for long.
 * @param publishedRetention how long published rows are kept for audit before cleanup
 */
@Validated
@ConfigurationProperties("commerceflow.outbox")
public record OutboxProperties(
    boolean relayEnabled,
    @NotNull Duration pollInterval,
    @Min(1) @Max(500) int batchSize,
    @NotNull Duration lease,
    @NotNull Duration sendTimeout,
    @NotNull Duration backoffBase,
    @NotNull Duration backoffMax,
    @NotNull Duration publishedRetention) {

  @AssertTrue(message = "lease must be longer than sendTimeout")
  public boolean isLeaseLongerThanSend() {
    return lease != null && sendTimeout != null && lease.compareTo(sendTimeout) > 0;
  }

  @AssertTrue(message = "backoffBase must not exceed backoffMax")
  public boolean isBackoffOrdered() {
    return backoffBase != null && backoffMax != null && backoffBase.compareTo(backoffMax) <= 0;
  }
}
