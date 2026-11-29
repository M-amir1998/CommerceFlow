package io.github.mamir1998.commerceflow.gateway;

import java.util.List;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import reactor.core.publisher.Mono;

/**
 * Takes one token from a bucket in Redis (see {@code ratelimit/token-bucket.lua}). The script runs
 * atomically on the Redis server and uses the server's clock, so all gateway replicas share one
 * bucket per key and never race each other.
 */
class RedisTokenBucket {

  /** Outcome of one attempt; {@code retryAfterMillis} is 0 when allowed. */
  record Decision(boolean allowed, long remaining, long retryAfterMillis) {}

  @SuppressWarnings({"rawtypes", "unchecked"})
  private static final RedisScript<List> SCRIPT =
      RedisScript.of(new ClassPathResource("ratelimit/token-bucket.lua"), List.class);

  private final ReactiveStringRedisTemplate redis;

  RedisTokenBucket(ReactiveStringRedisTemplate redis) {
    this.redis = redis;
  }

  Mono<Decision> take(String key, RateLimitProperties.Limit limit) {
    return redis
        .execute(
            SCRIPT,
            List.of(key),
            List.of(Integer.toString(limit.capacity()), Double.toString(limit.refillPerSecond())))
        .collectList()
        .map(RedisTokenBucket::decision);
  }

  /**
   * The script returns three integers; depending on the driver they arrive as one list or three.
   */
  private static Decision decision(List<?> emitted) {
    List<?> r = emitted.size() == 1 && emitted.get(0) instanceof List<?> l ? l : emitted;
    if (r.size() != 3) {
      throw new IllegalStateException("unexpected token bucket reply of size " + r.size());
    }
    return new Decision(
        ((Number) r.get(0)).longValue() == 1,
        ((Number) r.get(1)).longValue(),
        ((Number) r.get(2)).longValue());
  }
}
