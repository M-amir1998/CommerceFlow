package io.github.mamir1998.commerceflow.product.config;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.mamir1998.commerceflow.product.PostgresIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * With a real server, the lookup path has already served requests by the time the application is
 * ready: the warm-up runs before readiness, against the real port, database and filter chain.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class LookupWarmUpIT extends PostgresIntegrationTest {

  @Autowired LookupWarmUp warmUp;

  @Test
  void theLookupPathIsWarmedThroughTheRealPortBeforeReadiness() {
    LookupWarmUp.Result result = warmUp.result();
    assertThat(result.failed()).as("every warm-up lookup answered 200").isZero();
    assertThat(result.ok()).as("sequential and concurrent rounds ran").isGreaterThanOrEqualTo(3);
  }
}
