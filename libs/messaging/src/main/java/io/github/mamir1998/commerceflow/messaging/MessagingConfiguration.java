package io.github.mamir1998.commerceflow.messaging;

import io.github.mamir1998.commerceflow.contracts.events.EnvelopeCodec;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Wiring for the outbox. Services opt in explicitly with
 * {@code @Import(MessagingConfiguration.class)} and must provide a {@link Clock} bean and an {@code
 * outbox_message} table in their own schema.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(OutboxProperties.class)
public class MessagingConfiguration {

  @Bean
  @ConditionalOnMissingBean
  EnvelopeCodec envelopeCodec() {
    return new EnvelopeCodec();
  }

  /** Micrometer Tracing when the service has it (all do), otherwise no trace propagation. */
  @Bean
  @ConditionalOnMissingBean
  TracePropagation tracePropagation(
      ObjectProvider<io.micrometer.tracing.Tracer> tracer,
      ObjectProvider<io.micrometer.tracing.propagation.Propagator> propagator) {
    io.micrometer.tracing.Tracer t = tracer.getIfAvailable();
    io.micrometer.tracing.propagation.Propagator p = propagator.getIfAvailable();
    return t == null || p == null ? TracePropagation.NONE : new TracePropagation.Micrometer(t, p);
  }

  @Bean
  OutboxWriter outboxWriter(JdbcClient jdbc, EnvelopeCodec codec, TracePropagation tracing) {
    return new OutboxWriter(jdbc, codec, tracing);
  }

  @Bean
  OutboxStore outboxStore(JdbcClient jdbc) {
    return new OutboxStore(jdbc);
  }

  @Bean
  InboxStore inboxStore(JdbcClient jdbc) {
    return new InboxStore(jdbc);
  }

  /**
   * Picked up by Spring Boot's listener container factory for every {@code @KafkaListener}: poison
   * messages to the DLQ, database outages retried indefinitely, other errors retried briefly.
   */
  @Bean
  CommonErrorHandler kafkaConsumerErrorHandler(
      KafkaTemplate<String, byte[]> kafka, MeterRegistry meters) {
    return ConsumerErrorHandling.deadLetteringErrorHandler(kafka, meters);
  }

  @Bean
  OutboxRelay outboxRelay(
      OutboxStore store,
      KafkaTemplate<String, byte[]> kafka,
      TransactionTemplate tx,
      EnvelopeCodec codec,
      OutboxProperties properties,
      Clock clock,
      @Value("${spring.application.name}") String producerName,
      ObjectProvider<RelayFaultHook> faultHook,
      TracePropagation tracing,
      MeterRegistry meters) {
    return new OutboxRelay(
        store,
        kafka,
        tx,
        codec,
        properties,
        clock,
        producerName,
        faultHook.getIfAvailable(() -> RelayFaultHook.NONE),
        tracing,
        meters);
  }

  /**
   * Backlog gauges: {@code outbox.pending}, {@code outbox.failed} (alert when > 0) and {@code
   * outbox.oldest.pending.age.seconds} (alert when it keeps growing). Values are refreshed by the
   * relay scheduler, not by every metrics scrape, so a scrape never queries the database.
   */
  @Bean
  OutboxBacklogGauges outboxBacklogGauges(OutboxStore store, Clock clock, MeterRegistry meters) {
    return new OutboxBacklogGauges(store, clock, meters);
  }

  /** Scheduled relay and cleanup; disabled with {@code commerceflow.outbox.relay-enabled=false}. */
  @Configuration(proxyBeanMethods = false)
  @EnableScheduling
  @ConditionalOnProperty(name = "commerceflow.outbox.relay-enabled", havingValue = "true")
  static class RelayScheduling {

    private static final Logger log = LoggerFactory.getLogger(RelayScheduling.class);
    private static final int MAX_BATCHES_PER_RUN = 20;

    private final OutboxRelay relay;
    private final OutboxStore store;
    private final OutboxBacklogGauges gauges;
    private final OutboxProperties properties;
    private final Clock clock;
    private final InboxStore inbox;
    private final Duration inboxRetention;

    RelayScheduling(
        OutboxRelay relay,
        OutboxStore store,
        OutboxBacklogGauges gauges,
        OutboxProperties properties,
        Clock clock,
        InboxStore inbox,
        @Value("${commerceflow.inbox.retention:P7D}") Duration inboxRetention) {
      this.relay = relay;
      this.store = store;
      this.gauges = gauges;
      this.properties = properties;
      this.clock = clock;
      this.inbox = inbox;
      this.inboxRetention = inboxRetention;
    }

    /** Drains full batches back to back (bounded), then waits {@code poll-interval}. */
    @Scheduled(fixedDelayString = "${commerceflow.outbox.poll-interval}")
    void relay() {
      try {
        for (int i = 0; i < MAX_BATCHES_PER_RUN; i++) {
          if (relay.relayOnce() < properties.batchSize()) {
            break;
          }
        }
      } catch (RuntimeException e) {
        log.warn("Outbox relay run failed; will retry", e);
      }
      gauges.refresh();
    }

    @Scheduled(fixedDelayString = "PT10M", initialDelayString = "PT1M")
    void cleanup() {
      try {
        int deleted =
            store.deletePublishedBefore(
                clock.instant().minus(properties.publishedRetention()), 1000);
        if (deleted > 0) {
          log.info("Deleted {} published outbox rows past retention", deleted);
        }
      } catch (RuntimeException e) {
        log.warn("Outbox cleanup failed; will retry", e);
      }
    }
  }

  /** Holds the last backlog snapshot for the gauges. */
  public static final class OutboxBacklogGauges {
    private final OutboxStore store;
    private final AtomicReference<OutboxStore.Backlog> last =
        new AtomicReference<>(new OutboxStore.Backlog(0, 0, java.util.Optional.empty()));

    OutboxBacklogGauges(OutboxStore store, Clock clock, MeterRegistry meters) {
      this.store = store;
      Gauge.builder("outbox.pending", last, r -> r.get().pending()).register(meters);
      Gauge.builder("outbox.failed", last, r -> r.get().failed()).register(meters);
      Gauge.builder(
              "outbox.oldest.pending.age.seconds",
              last,
              r ->
                  r.get()
                      .oldestPendingCreatedAt()
                      .map(t -> (double) Duration.between(t, clock.instant()).toSeconds())
                      .orElse(0.0))
          .register(meters);
    }

    public void refresh() {
      try {
        last.set(store.backlog());
      } catch (RuntimeException e) {
        // Keep the previous values; the next refresh retries.
      }
    }

    public OutboxStore.Backlog current() {
      return last.get();
    }
  }
}
