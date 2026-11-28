package io.github.mamir1998.commerceflow.product;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Base class for tests against a real PostgreSQL in Docker (Testcontainers). H2 or mocks would not
 * show PostgreSQL's constraint, locking and isolation behaviour, which these tests exist to check.
 *
 * <p>One container is shared by all integration test classes in a JVM (started once in the static
 * initializer) to keep memory and runtime low. Testcontainers' Ryuk sidecar removes it when the JVM
 * exits. {@link ServiceConnection} points the Spring datasource at it.
 */
@SpringBootTest
@ActiveProfiles("it")
public abstract class PostgresIntegrationTest {

  /** Same major/minor as the Compose stack. Digest is pinned in compose.yaml. */
  public static final DockerImageName POSTGRES_IMAGE =
      DockerImageName.parse("postgres:18.7-alpine3.24");

  @ServiceConnection
  static final PostgreSQLContainer POSTGRES =
      new PostgreSQLContainer(POSTGRES_IMAGE)
          .withDatabaseName("catalog")
          .withUsername("catalog_test")
          .withPassword("synthetic-test-only");

  static {
    POSTGRES.start();
  }
}
