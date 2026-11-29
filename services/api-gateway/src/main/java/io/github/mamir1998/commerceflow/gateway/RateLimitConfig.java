package io.github.mamir1998.commerceflow.gateway;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;

/** Rate limiting is on unless {@code commerceflow.gateway.rate-limit.enabled=false}. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(RateLimitProperties.class)
@ConditionalOnProperty(
    name = "commerceflow.gateway.rate-limit.enabled",
    havingValue = "true",
    matchIfMissing = true)
class RateLimitConfig {

  private static final Logger log = LoggerFactory.getLogger(RateLimitConfig.class);

  @Bean
  RedisTokenBucket redisTokenBucket(ReactiveStringRedisTemplate redis) {
    return new RedisTokenBucket(redis);
  }

  /**
   * Opens the Redis connection at startup. Otherwise the first decision also pays for connecting
   * and authenticating, which exceeded the then 200 ms deadline in the Compose stack: the first
   * catalog read failed open, and the first order write would have been refused (fail closed). If
   * Redis is down at startup, the gateway still starts; decisions then follow the failure policy.
   */
  @Bean
  ApplicationRunner warmRateLimiterConnection(ReactiveStringRedisTemplate redis) {
    return args -> {
      try {
        redis.execute(c -> c.ping()).blockLast(Duration.ofSeconds(5));
      } catch (RuntimeException e) {
        log.warn("Rate limiter Redis not reachable at startup: {}", e.getClass().getSimpleName());
      }
    };
  }

  @Bean
  RateLimitFilter rateLimitFilter(
      RedisTokenBucket bucket, RateLimitProperties properties, MeterRegistry meters) {
    return new RateLimitFilter(bucket, properties, meters);
  }
}
