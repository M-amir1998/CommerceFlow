package io.github.mamir1998.commerceflow.messaging;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/** Shared containers, a controllable clock and a test-only fault hook for the messaging tests. */
final class MessagingTestSupport {

  private MessagingTestSupport() {}

  static final PostgreSQLContainer POSTGRES =
      new PostgreSQLContainer(DockerImageName.parse("postgres:18.7-alpine3.24"))
          .withDatabaseName("messaging")
          .withUsername("messaging_test")
          .withPassword("synthetic-test-only");

  static final KafkaContainer KAFKA =
      new KafkaContainer(DockerImageName.parse("apache/kafka:4.2.2"));

  static {
    POSTGRES.start();
    KAFKA.start();
  }

  /** Minimal application for the library's integration tests. */
  @SpringBootConfiguration
  @EnableAutoConfiguration
  @Import(MessagingConfiguration.class)
  static class TestApp {

    @Bean
    @Primary
    MutableClock clock() {
      return new MutableClock(Instant.parse("2026-06-01T10:00:00Z"));
    }

    /** Services get a registry from Actuator; the library test app needs its own. */
    @Bean
    SimpleMeterRegistry meterRegistry() {
      return new SimpleMeterRegistry();
    }

    @Bean
    CrashAfterPublish crashAfterPublish() {
      return new CrashAfterPublish();
    }
  }

  static final class MutableClock extends Clock {
    private final AtomicReference<Instant> now;

    MutableClock(Instant start) {
      now = new AtomicReference<>(start);
    }

    void advance(Duration d) {
      now.updateAndGet(t -> t.plus(d));
    }

    @Override
    public Instant instant() {
      return now.get();
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      throw new UnsupportedOperationException();
    }
  }

  /** Simulates a crash between broker ack and outbox mark for selected message ids. */
  static final class CrashAfterPublish implements RelayFaultHook {
    private final Set<UUID> armed = ConcurrentHashMap.newKeySet();

    void armOnce(UUID messageId) {
      armed.add(messageId);
    }

    void disarm() {
      armed.clear();
    }

    @Override
    public void afterPublishBeforeMark(UUID messageId) {
      if (armed.remove(messageId)) {
        throw new IllegalStateException("simulated crash after publish, before mark");
      }
    }
  }
}
