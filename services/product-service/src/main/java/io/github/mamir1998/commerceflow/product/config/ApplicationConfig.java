package io.github.mamir1998.commerceflow.product.config;

import io.github.mamir1998.commerceflow.product.application.CatalogProperties;
import io.github.mamir1998.commerceflow.product.application.IdGenerator;
import java.time.Clock;
import java.util.UUID;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Wiring for infrastructure-free collaborators. Tests replace these beans with fixed versions. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(CatalogProperties.class)
class ApplicationConfig {

  /** All timestamps are UTC instants; tests inject a fixed clock for determinism. */
  @Bean
  Clock clock() {
    return Clock.systemUTC();
  }

  @Bean
  IdGenerator idGenerator() {
    return UUID::randomUUID;
  }
}
