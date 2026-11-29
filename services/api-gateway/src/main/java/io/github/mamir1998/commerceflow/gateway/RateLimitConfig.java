package io.github.mamir1998.commerceflow.gateway;

import io.micrometer.core.instrument.MeterRegistry;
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

  @Bean
  RedisTokenBucket redisTokenBucket(ReactiveStringRedisTemplate redis) {
    return new RedisTokenBucket(redis);
  }

  @Bean
  RateLimitFilter rateLimitFilter(
      RedisTokenBucket bucket, RateLimitProperties properties, MeterRegistry meters) {
    return new RateLimitFilter(bucket, properties, meters);
  }
}
