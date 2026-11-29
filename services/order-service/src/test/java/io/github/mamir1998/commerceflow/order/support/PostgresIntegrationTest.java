package io.github.mamir1998.commerceflow.order.support;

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
 * Base for order-service tests against real PostgreSQL (one container per JVM). The catalog is
 * replaced by {@link StubCatalog}; no identity provider is needed because tests authenticate with
 * Spring Security's JWT test support.
 */
@SpringBootTest
@ActiveProfiles("it")
@Import(PostgresIntegrationTest.StubCatalogConfig.class)
public abstract class PostgresIntegrationTest {

  @ServiceConnection
  static final PostgreSQLContainer POSTGRES =
      new PostgreSQLContainer(DockerImageName.parse("postgres:18.7-alpine3.24"))
          .withDatabaseName("orders")
          .withUsername("orders_test")
          .withPassword("synthetic-test-only");

  static {
    POSTGRES.start();
  }

  @Autowired protected StubCatalog catalog;
  @Autowired protected JdbcClient jdbc;

  @TestConfiguration(proxyBeanMethods = false)
  static class StubCatalogConfig {
    @Bean
    @Primary
    StubCatalog stubCatalog() {
      return new StubCatalog();
    }
  }

  protected void resetDatabase() {
    jdbc.sql("DELETE FROM outbox_message").update();
    jdbc.sql("DELETE FROM inbox_message").update();
    jdbc.sql("DELETE FROM saga_audit").update();
    jdbc.sql("DELETE FROM idempotency_record").update();
    jdbc.sql("DELETE FROM order_line").update();
    jdbc.sql("DELETE FROM customer_order").update();
    catalog.reset();
  }
}
