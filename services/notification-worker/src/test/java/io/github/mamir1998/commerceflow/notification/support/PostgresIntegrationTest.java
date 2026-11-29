package io.github.mamir1998.commerceflow.notification.support;

import io.github.mamir1998.commerceflow.notification.application.NotificationSink;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Base class for tests against real PostgreSQL in Docker (one container per JVM). The clock is a
 * {@link MutableClock} and the sink a {@link RecordingSink} that tests can make fail.
 */
@SpringBootTest
@ActiveProfiles("it")
@Import(PostgresIntegrationTest.TestConfig.class)
public abstract class PostgresIntegrationTest {

  public static final Instant START = Instant.parse("2026-06-01T10:00:00Z");

  @ServiceConnection
  static final PostgreSQLContainer POSTGRES =
      new PostgreSQLContainer(DockerImageName.parse("postgres:18.7-alpine3.24"))
          .withDatabaseName("notifications")
          .withUsername("notifications_test")
          .withPassword("synthetic-test-only");

  static {
    POSTGRES.start();
  }

  @Autowired protected MutableClock clock;
  @Autowired protected JdbcClient jdbc;
  @Autowired protected RecordingSink sink;

  @TestConfiguration(proxyBeanMethods = false)
  static class TestConfig {
    @Bean
    @Primary
    MutableClock testClock() {
      return new MutableClock(START);
    }

    @Bean
    @Primary
    RecordingSink recordingSink() {
      return new RecordingSink();
    }
  }

  /** Empties all tables, resets the clock and the sink. Call from {@code @BeforeEach}. */
  protected void reset() {
    jdbc.sql("DELETE FROM notification").update();
    jdbc.sql("DELETE FROM inbox_message").update();
    clock.set(START);
    sink.reset();
  }

  /** Sink double: records deliveries and fails the next {@code n} sends on request. */
  public static final class RecordingSink implements NotificationSink {
    private final java.util.List<String> delivered =
        java.util.Collections.synchronizedList(new java.util.ArrayList<>());
    private final java.util.concurrent.atomic.AtomicInteger failNext =
        new java.util.concurrent.atomic.AtomicInteger();

    @Override
    public void send(java.util.UUID id, String recipient, String body) {
      if (failNext.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0) {
        throw new IllegalStateException("simulated sink outage");
      }
      delivered.add(id + "|" + recipient);
    }

    public void failNext(int n) {
      failNext.set(n);
    }

    public java.util.List<String> delivered() {
      return java.util.List.copyOf(delivered);
    }

    void reset() {
      delivered.clear();
      failNext.set(0);
    }
  }
}
