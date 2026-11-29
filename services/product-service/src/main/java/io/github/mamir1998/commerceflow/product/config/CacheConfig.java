package io.github.mamir1998.commerceflow.product.config;

import io.github.mamir1998.commerceflow.product.adapter.out.cache.RedisProductCache;
import io.github.mamir1998.commerceflow.product.application.ProductCache;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Product read cache. With {@code commerceflow.catalog.cache.enabled=false}, or if no Redis is
 * configured, the service reads PostgreSQL only. Redis is optional for this service: its health
 * indicator is disabled, so an outage degrades latency but never marks the service down.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(CacheConfig.CacheProperties.class)
class CacheConfig {

  private static final Logger log = LoggerFactory.getLogger(CacheConfig.class);

  /**
   * @param ttl upper bound on how long an entry, including a stale one, can be served
   * @param breakerOpenFor how long reads skip Redis after the breaker opens
   */
  @ConfigurationProperties("commerceflow.catalog.cache")
  record CacheProperties(
      @DefaultValue("true") boolean enabled,
      @DefaultValue("30s") Duration ttl,
      @DefaultValue("10s") Duration breakerOpenFor) {}

  @Bean
  @ConditionalOnProperty(
      name = "commerceflow.catalog.cache.enabled",
      havingValue = "true",
      matchIfMissing = true)
  CircuitBreakerRegistry cacheBreakers(CacheProperties properties, MeterRegistry meters) {
    CircuitBreakerConfig config =
        CircuitBreakerConfig.custom()
            .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
            .slidingWindowSize(20)
            .minimumNumberOfCalls(5)
            .failureRateThreshold(50)
            .waitDurationInOpenState(properties.breakerOpenFor())
            .permittedNumberOfCallsInHalfOpenState(2)
            .build();
    CircuitBreakerRegistry registry = CircuitBreakerRegistry.of(config);
    // Exposes resilience4j.circuitbreaker.state and call counters, tagged name=catalog-cache.
    TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(registry).bindTo(meters);
    return registry;
  }

  @Bean
  @ConditionalOnProperty(
      name = "commerceflow.catalog.cache.enabled",
      havingValue = "true",
      matchIfMissing = true)
  ProductCache redisProductCache(
      StringRedisTemplate redis,
      JsonMapper json,
      CircuitBreakerRegistry cacheBreakers,
      CacheProperties properties,
      MeterRegistry meters) {
    CircuitBreaker breaker = cacheBreakers.circuitBreaker("catalog-cache");
    breaker
        .getEventPublisher()
        .onStateTransition(
            e -> log.warn("Catalog cache circuit breaker: {}", e.getStateTransition()));
    return new RedisProductCache(redis, json, breaker, properties.ttl(), meters);
  }

  @Bean
  @ConditionalOnProperty(name = "commerceflow.catalog.cache.enabled", havingValue = "false")
  ProductCache noProductCache() {
    return ProductCache.NONE;
  }
}
