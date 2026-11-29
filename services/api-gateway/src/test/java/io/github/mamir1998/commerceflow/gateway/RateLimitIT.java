package io.github.mamir1998.commerceflow.gateway;

import static com.github.tomakehurst.wiremock.client.WireMock.exactly;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * The limiter against a real Redis: limits per subject and per client address, 429 with {@code
 * Retry-After}, refill over time, one shared bucket across gateway replicas, and the declared
 * failure modes when Redis is unavailable (order writes closed, reads open).
 */
@TestPropertySource(
    properties = {
      "commerceflow.gateway.rate-limit.order-write.capacity=3",
      "commerceflow.gateway.rate-limit.order-write.refill-per-second=0.5",
      "commerceflow.gateway.rate-limit.catalog-read.capacity=5",
      "commerceflow.gateway.rate-limit.catalog-read.refill-per-second=0.5"
    })
class RateLimitIT extends GatewayTestBase {

  /** Same version as compose.yaml (digest pinned there). */
  @ServiceConnection(name = "redis")
  static final GenericContainer<?> REDIS =
      new GenericContainer<>(DockerImageName.parse("redis:8.12.0-alpine")).withExposedPorts(6379);

  static {
    REDIS.start();
  }

  private static final String ORDER = "{\"items\":[{\"sku\":\"MUG-1\",\"quantity\":1}]}";

  @Autowired private ReactiveStringRedisTemplate redis;
  @Autowired private RedisTokenBucket bucket;
  @Autowired private RateLimitProperties properties;
  @Autowired private MeterRegistry meters;

  @BeforeEach
  void emptyBuckets() {
    redis.execute(c -> c.serverCommands().flushAll()).blockLast(Duration.ofSeconds(5));
  }

  @AfterEach
  void redisRunning() {
    if (paused()) {
      DockerClientFactory.instance().client().unpauseContainerCmd(REDIS.getContainerId()).exec();
    }
  }

  @Test
  void orderWritesBeyondTheBurstGet429WithRetryAfterAndNeverReachTheOrderService()
      throws Exception {
    String alice = token();
    for (int remaining = 2; remaining >= 0; remaining--) {
      HttpResponse<String> ok = placeOrder(alice);
      assertThat(ok.statusCode()).isEqualTo(202);
      assertThat(ok.headers().firstValue("X-RateLimit-Remaining")).hasValue("" + remaining);
    }

    HttpResponse<String> limited = placeOrder(alice);
    assertThat(limited.statusCode()).isEqualTo(429);
    assertThat(limited.headers().firstValue("Content-Type")).hasValue("application/problem+json");
    assertThat(limited.body()).contains("\"status\":429").contains("requestId");
    // Refill 0.5 tokens/s: the next token is 2 s away.
    assertThat(Long.parseLong(limited.headers().firstValue("Retry-After").orElseThrow()))
        .isBetween(1L, 2L);
    UPSTREAM.verify(exactly(3), postRequestedFor(urlEqualTo("/api/v1/orders")));

    // Another customer has their own bucket.
    assertThat(placeOrder(token(c -> c.subject("bob"))).statusCode()).isEqualTo(202);

    // And alice gets a token back after the refill interval.
    await()
        .atMost(Duration.ofSeconds(5))
        .pollInterval(Duration.ofMillis(250))
        .until(() -> placeOrder(alice).statusCode() == 202);
  }

  @Test
  void catalogReadsAreLimitedPerClientAddress() throws Exception {
    for (int i = 0; i < 5; i++) {
      assertThat(send("GET", "/api/v1/products", null).statusCode()).isEqualTo(200);
    }
    assertThat(send("GET", "/api/v1/products", null).statusCode()).isEqualTo(429);
  }

  @Test
  void keysAreNamespacedHashedAndExpire() throws Exception {
    placeOrder(token());
    List<String> keys =
        redis.keys("cf:rl:v1:order-write:*").collectList().block(Duration.ofSeconds(5));
    assertThat(keys).hasSize(1);
    assertThat(keys.get(0)).doesNotContain("alice").matches("cf:rl:v1:order-write:[0-9a-f]{32}");
    Duration ttl = redis.getExpire(keys.get(0)).block(Duration.ofSeconds(5));
    // capacity / rate = 6 s to refill completely, plus 1 s.
    assertThat(ttl).isPositive().isLessThanOrEqualTo(Duration.ofSeconds(7));
  }

  /**
   * Two independent clients of the same Redis, as two gateway replicas would be. Under 40
   * concurrent attempts on one key, exactly the bucket's capacity is granted: the limit is global,
   * not per instance.
   */
  @Test
  void twoReplicasShareOneBucketUnderConcurrency() throws Exception {
    LettuceConnectionFactory second =
        new LettuceConnectionFactory(
            new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379)));
    second.afterPropertiesSet();
    second.start();
    try {
      RedisTokenBucket replicaB = new RedisTokenBucket(new ReactiveStringRedisTemplate(second));
      RateLimitProperties.Limit limit = new RateLimitProperties.Limit(10, 0.001, false);
      String key = RateLimitFilter.key("order-write", "shared-subject");

      List<Callable<Boolean>> attempts = new ArrayList<>();
      for (int i = 0; i < 40; i++) {
        RedisTokenBucket replica = i % 2 == 0 ? bucket : replicaB;
        attempts.add(() -> replica.take(key, limit).block(Duration.ofSeconds(5)).allowed());
      }
      long granted;
      try (ExecutorService pool = Executors.newFixedThreadPool(16)) {
        granted = 0;
        for (Future<Boolean> f : pool.invokeAll(attempts)) {
          granted += f.get() ? 1 : 0;
        }
      }
      assertThat(granted).isEqualTo(10);
    } finally {
      second.destroy();
    }
  }

  @Test
  void whenRedisIsDownOrderWritesFailClosedAndReadsFailOpen() throws Exception {
    double rejected = count("order-write", "degraded_rejected");
    double allowed = count("catalog-read", "degraded_allowed");
    pause();

    HttpResponse<String> write = placeOrder(token());
    assertThat(write.statusCode()).isEqualTo(503);
    assertThat(write.headers().firstValue("Retry-After")).hasValue("1");
    assertThat(write.body()).contains("\"status\":503").doesNotContain("Redis");
    UPSTREAM.verify(exactly(0), postRequestedFor(urlEqualTo("/api/v1/orders")));

    assertThat(send("GET", "/api/v1/products", null).statusCode()).isEqualTo(200);

    assertThat(count("order-write", "degraded_rejected")).isEqualTo(rejected + 1);
    assertThat(count("catalog-read", "degraded_allowed")).isEqualTo(allowed + 1);
    assertThat(properties.redisTimeout()).isEqualTo(Duration.ofMillis(500));
  }

  private HttpResponse<String> placeOrder(String token) throws Exception {
    return send(
        "POST",
        "/api/v1/orders",
        ORDER,
        "Authorization",
        "Bearer " + token,
        "Idempotency-Key",
        "k-" + System.nanoTime(),
        "Content-Type",
        "application/json");
  }

  private double count(String policy, String result) {
    Counter c =
        meters
            .find("gateway.ratelimit.decisions")
            .tag("policy", policy)
            .tag("result", result)
            .counter();
    return c == null ? 0 : c.count();
  }

  private static void pause() {
    DockerClientFactory.instance().client().pauseContainerCmd(REDIS.getContainerId()).exec();
  }

  private static boolean paused() {
    return Boolean.TRUE.equals(
        DockerClientFactory.instance()
            .client()
            .inspectContainerCmd(REDIS.getContainerId())
            .exec()
            .getState()
            .getPaused());
  }
}
