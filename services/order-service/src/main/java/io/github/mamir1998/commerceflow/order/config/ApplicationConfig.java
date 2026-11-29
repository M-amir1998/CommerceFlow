package io.github.mamir1998.commerceflow.order.config;

import io.github.mamir1998.commerceflow.messaging.MessagingConfiguration;
import io.github.mamir1998.commerceflow.order.adapter.out.catalog.HttpCatalogClient;
import io.github.mamir1998.commerceflow.order.adapter.out.catalog.ResilientCatalogPort;
import io.github.mamir1998.commerceflow.order.application.CatalogPort;
import io.github.mamir1998.commerceflow.order.application.IdGenerator;
import io.github.mamir1998.commerceflow.order.application.OrderProperties;
import io.github.mamir1998.commerceflow.order.application.saga.SagaProperties;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.micrometer.tagged.TaggedBulkheadMetrics;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.info.License;
import io.swagger.v3.oas.models.servers.Server;
import jakarta.validation.constraints.NotNull;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.validation.annotation.Validated;

/** Wiring of ports to adapters and of infrastructure-free collaborators. */
@Configuration(proxyBeanMethods = false)
@Import(MessagingConfiguration.class)
@EnableConfigurationProperties({
  OrderProperties.class,
  SagaProperties.class,
  ApplicationConfig.CatalogClientProperties.class
})
class ApplicationConfig {

  /**
   * @param baseUrl product-service base URL
   * @param connectTimeout TCP connect deadline
   * @param readTimeout deadline for the response once connected
   * @param maxConcurrentCalls bulkhead size: lookups beyond it are rejected at once (503)
   * @param breakerOpenFor how long lookups fail fast after the circuit breaker opens
   */
  @Validated
  @ConfigurationProperties("commerceflow.catalog-client")
  record CatalogClientProperties(
      @NotNull URI baseUrl,
      @NotNull Duration connectTimeout,
      @NotNull Duration readTimeout,
      @DefaultValue("16") int maxConcurrentCalls,
      @DefaultValue("15s") Duration breakerOpenFor) {}

  private static final Logger log = LoggerFactory.getLogger(ApplicationConfig.class);

  @Bean
  Clock clock() {
    return Clock.systemUTC();
  }

  @Bean
  IdGenerator idGenerator() {
    return UUID::randomUUID;
  }

  /**
   * The HTTP client behind a bulkhead and a circuit breaker. Their state and call counts are
   * exported as {@code resilience4j.circuitbreaker.*} and {@code resilience4j.bulkhead.*} with
   * {@code name=catalog}; breaker transitions are also logged.
   */
  @Bean
  CatalogPort catalogPort(
      CatalogClientProperties props,
      MeterRegistry meters,
      io.micrometer.observation.ObservationRegistry observations) {
    CircuitBreakerRegistry breakers =
        CircuitBreakerRegistry.of(
            CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(20)
                .minimumNumberOfCalls(10)
                .failureRateThreshold(50)
                .waitDurationInOpenState(props.breakerOpenFor())
                .permittedNumberOfCallsInHalfOpenState(3)
                .build());
    BulkheadRegistry bulkheads =
        BulkheadRegistry.of(
            BulkheadConfig.custom()
                .maxConcurrentCalls(props.maxConcurrentCalls())
                .maxWaitDuration(Duration.ZERO)
                .build());
    TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(breakers).bindTo(meters);
    TaggedBulkheadMetrics.ofBulkheadRegistry(bulkheads).bindTo(meters);
    CircuitBreaker breaker = breakers.circuitBreaker("catalog");
    breaker
        .getEventPublisher()
        .onStateTransition(e -> log.warn("Catalog circuit breaker: {}", e.getStateTransition()));
    return new ResilientCatalogPort(
        new HttpCatalogClient(
            props.baseUrl(), props.connectTimeout(), props.readTimeout(), observations),
        breaker,
        bulkheads.bulkhead("catalog"));
  }

  @Bean
  OpenAPI orderServiceOpenApi() {
    return new OpenAPI()
        .info(
            new Info()
                .title("CommerceFlow order service")
                .version("v1")
                .description(
                    "Checkout API. Requires a bearer JWT; the customer is the token subject."
                        + " POST /orders needs an Idempotency-Key and answers 202 Accepted: the"
                        + " order is durable and progresses asynchronously. Errors are RFC 9457"
                        + " problem details with a stable 'code'.")
                .license(new License().name("MIT")))
        .servers(List.of(new Server().url("/").description("Same origin as this document")));
  }
}
