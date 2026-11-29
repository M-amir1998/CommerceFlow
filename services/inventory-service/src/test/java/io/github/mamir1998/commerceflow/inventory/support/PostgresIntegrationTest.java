package io.github.mamir1998.commerceflow.inventory.support;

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
 * Base class for tests against real PostgreSQL in Docker. Locking, constraint and isolation
 * behaviour is the subject of these tests, so H2 or mocks would prove nothing.
 *
 * <p>One container per JVM, shared by all integration test classes. The application clock is
 * replaced with a {@link MutableClock} so tests can pass deadlines without sleeping.
 */
@SpringBootTest
@ActiveProfiles("it")
@Import(PostgresIntegrationTest.TestClockConfig.class)
public abstract class PostgresIntegrationTest {

  public static final Instant START = Instant.parse("2026-06-01T10:00:00Z");

  @ServiceConnection
  static final PostgreSQLContainer POSTGRES =
      new PostgreSQLContainer(DockerImageName.parse("postgres:18.7-alpine3.24"))
          .withDatabaseName("inventory")
          .withUsername("inventory_test")
          .withPassword("synthetic-test-only");

  static {
    POSTGRES.start();
  }

  @Autowired protected MutableClock clock;
  @Autowired protected JdbcClient jdbc;

  @TestConfiguration(proxyBeanMethods = false)
  static class TestClockConfig {
    @Bean
    @Primary
    MutableClock testClock() {
      return new MutableClock(START);
    }
  }

  /** Empties all tables (children first) and resets the clock. Call from {@code @BeforeEach}. */
  protected void resetDatabase() {
    jdbc.sql("DELETE FROM outbox_message").update();
    jdbc.sql("DELETE FROM inbox_message").update();
    jdbc.sql("DELETE FROM stock_movement").update();
    jdbc.sql("DELETE FROM reservation_line").update();
    jdbc.sql("DELETE FROM reservation").update();
    jdbc.sql("DELETE FROM stock_item").update();
    clock.set(START);
  }
}
