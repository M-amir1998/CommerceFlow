package io.github.mamir1998.commerceflow.product;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * Smoke test: the Spring context starts with the default configuration and no external services.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
class ProductServiceApplicationTest {

  @Test
  void contextLoads() {
    // Fails if any bean definition or configuration property is invalid.
  }
}
