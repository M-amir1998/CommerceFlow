package io.github.mamir1998.commerceflow.gateway;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Rate-limit policies. Each is a token bucket: {@code capacity} requests in a burst, refilled at
 * {@code refillPerSecond}. {@code failOpen} decides what happens when Redis cannot answer within
 * {@code redisTimeout}: allow (and count) or reject with 503. Defaults live in application.yaml.
 */
@ConfigurationProperties("commerceflow.gateway.rate-limit")
record RateLimitProperties(
    @DefaultValue("true") boolean enabled,
    @DefaultValue("200ms") Duration redisTimeout,
    Limit catalogRead,
    Limit orderRead,
    Limit orderWrite) {

  /**
   * Limits are configured in application.yaml; a missing one is a startup error, not "no limit".
   */
  RateLimitProperties {
    if (enabled && (catalogRead == null || orderRead == null || orderWrite == null)) {
      throw new IllegalArgumentException("catalog-read, order-read and order-write must be set");
    }
  }

  record Limit(int capacity, double refillPerSecond, boolean failOpen) {
    Limit {
      if (capacity < 1 || refillPerSecond <= 0) {
        throw new IllegalArgumentException("capacity must be >= 1 and refill rate > 0");
      }
    }
  }
}
