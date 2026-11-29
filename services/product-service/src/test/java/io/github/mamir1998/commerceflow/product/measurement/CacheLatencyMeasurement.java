package io.github.mamir1998.commerceflow.product.measurement;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.mamir1998.commerceflow.product.PostgresIntegrationTest;
import io.github.mamir1998.commerceflow.product.application.ProductCatalogService;
import io.github.mamir1998.commerceflow.product.application.ProductCommands.CreateProduct;
import io.github.mamir1998.commerceflow.product.domain.Product;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Measurement, not a test: excluded from every normal build (the name matches neither *Test nor
 * *IT) and run on demand.
 *
 * <pre>
 * ./mvnw -Pintegration -pl services/product-service verify -Dit.test=CacheLatencyMeasurement
 * </pre>
 *
 * <p>Real HTTP over loopback against product-service with Testcontainers PostgreSQL and Redis. It
 * compares three read paths for the same product JSON:
 *
 * <ul>
 *   <li><b>PostgreSQL only</b>: {@code GET /by-sku/{sku}}, a unique-index lookup that never uses
 *       the cache (the baseline);
 *   <li><b>cache miss</b>: {@code GET /{id}} after the cache was emptied (Redis GET, database read,
 *       Redis SET);
 *   <li><b>cache hit</b>: {@code GET /{id}} with the entry present (Redis GET only).
 * </ul>
 *
 * <p>Results go to {@code target/measurements/} as Markdown. Absolute numbers depend on this
 * machine and Docker Desktop. Only the comparison between paths in one run is meaningful.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(
    properties = {"commerceflow.catalog.cache.enabled=true", "commerceflow.catalog.cache.ttl=10m"})
class CacheLatencyMeasurement extends PostgresIntegrationTest {

  @ServiceConnection(name = "redis")
  static final GenericContainer<?> REDIS =
      new GenericContainer<>(DockerImageName.parse("redis:8.12.0-alpine")).withExposedPorts(6379);

  static {
    REDIS.start();
  }

  private static final int PRODUCTS = 1000;
  private static final int HOT_SET = 200;
  private static final int WARMUP = 1000;
  private static final int SEQUENTIAL = 3000;
  private static final int CONCURRENT_REQUESTS = 6000;
  private static final int CLIENT_THREADS = 8;

  private static final HttpClient HTTP =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

  @LocalServerPort int port;
  @Autowired ProductCatalogService catalog;
  @Autowired StringRedisTemplate redis;
  @Autowired MeterRegistry meters;

  record Stats(String path, int n, double p50, double p95, double p99, double mean, double max) {
    static Stats of(String path, long[] nanos) {
      long[] s = nanos.clone();
      Arrays.sort(s);
      return new Stats(
          path,
          s.length,
          ms(s[(int) (s.length * 0.50)]),
          ms(s[(int) (s.length * 0.95)]),
          ms(s[(int) (s.length * 0.99)]),
          ms((long) Arrays.stream(s).average().orElse(0)),
          ms(s[s.length - 1]));
    }

    private static double ms(long nanos) {
      return nanos / 1_000_000.0;
    }
  }

  record Throughput(String path, int requests, int threads, double seconds, double perSecond) {}

  @Test
  void measure() throws Exception {
    List<Product> products = new ArrayList<>();
    for (int i = 0; i < PRODUCTS; i++) {
      products.add(
          catalog.create(
              new CreateProduct(String.format("BENCH-%05d", i), "Bench product " + i, 999, "EUR")));
    }
    List<Product> hot = products.subList(0, HOT_SET);
    String base = "http://127.0.0.1:" + port + "/api/v1/products/";

    // Warm the JVM, the connection pool and PostgreSQL's buffers on both paths.
    for (int i = 0; i < WARMUP; i++) {
      Product p = hot.get(i % HOT_SET);
      get(base + "by-sku/" + p.sku().value());
      get(base + p.id());
    }

    long[] database = new long[SEQUENTIAL];
    for (int i = 0; i < SEQUENTIAL; i++) {
      database[i] = timed(base + "by-sku/" + hot.get(i % HOT_SET).sku().value());
    }

    long[] miss = new long[SEQUENTIAL];
    for (int i = 0; i < SEQUENTIAL; i++) {
      Product p = hot.get(i % HOT_SET);
      redis.delete("cf:catalog:product:v1:" + p.id()); // not timed
      miss[i] = timed(base + p.id());
    }

    for (Product p : hot) {
      get(base + p.id()); // fill
    }
    double hitsBefore = counter("hit");
    long[] hit = new long[SEQUENTIAL];
    for (int i = 0; i < SEQUENTIAL; i++) {
      hit[i] = timed(base + hot.get(i % HOT_SET).id());
    }
    assertThat(counter("hit") - hitsBefore).as("every timed read was a hit").isEqualTo(SEQUENTIAL);

    List<Stats> latency =
        List.of(
            Stats.of("PostgreSQL only (GET /by-sku/{sku})", database),
            Stats.of("Cache miss (GET /{id}: Redis GET, SQL, Redis SET)", miss),
            Stats.of("Cache hit (GET /{id}: Redis GET only)", hit));
    List<Throughput> throughput =
        List.of(
            concurrent(
                "PostgreSQL only", i -> base + "by-sku/" + hot.get(i % HOT_SET).sku().value()),
            concurrent("Cache hit", i -> base + hot.get(i % HOT_SET).id()));

    write(latency, throughput);
  }

  private Throughput concurrent(String path, java.util.function.IntFunction<String> url)
      throws Exception {
    List<Callable<Void>> work = new ArrayList<>();
    int perThread = CONCURRENT_REQUESTS / CLIENT_THREADS;
    for (int t = 0; t < CLIENT_THREADS; t++) {
      int offset = t * perThread;
      work.add(
          () -> {
            for (int i = 0; i < perThread; i++) {
              get(url.apply(offset + i));
            }
            return null;
          });
    }
    long start = System.nanoTime();
    try (ExecutorService pool = Executors.newFixedThreadPool(CLIENT_THREADS)) {
      for (Future<Void> f : pool.invokeAll(work)) {
        f.get();
      }
    }
    double seconds = (System.nanoTime() - start) / 1e9;
    return new Throughput(
        path, CONCURRENT_REQUESTS, CLIENT_THREADS, seconds, CONCURRENT_REQUESTS / seconds);
  }

  private long timed(String url) throws Exception {
    long start = System.nanoTime();
    get(url);
    return System.nanoTime() - start;
  }

  private void get(String url) throws IOException, InterruptedException {
    HttpResponse<Void> r =
        HTTP.send(
            HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10)).build(),
            HttpResponse.BodyHandlers.discarding());
    if (r.statusCode() != 200) {
      throw new IllegalStateException(url + " answered " + r.statusCode());
    }
  }

  private double counter(String result) {
    var c = meters.find("catalog.cache.requests").tag("result", result).counter();
    return c == null ? 0 : c.count();
  }

  private void write(List<Stats> latency, List<Throughput> throughput) throws IOException {
    String runId =
        DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")
            .withZone(ZoneOffset.UTC)
            .format(Instant.now());
    StringBuilder md = new StringBuilder();
    md.append("Run ").append(runId).append(", Java ").append(Runtime.version());
    md.append(", ").append(Runtime.getRuntime().availableProcessors()).append(" CPUs visible\n\n");
    md.append("Sequential, one client, ")
        .append(SEQUENTIAL)
        .append(" requests per path over ")
        .append(HOT_SET)
        .append(" of ")
        .append(PRODUCTS)
        .append(" products, after ")
        .append(WARMUP)
        .append(" warm-up requests per path (milliseconds, client-side, loopback HTTP):\n\n");
    md.append("| Path | n | p50 | p95 | p99 | mean | max |\n|---|---|---|---|---|---|---|\n");
    for (Stats s : latency) {
      md.append(
          String.format(
              Locale.ROOT,
              "| %s | %d | %.2f | %.2f | %.2f | %.2f | %.2f |%n",
              s.path(),
              s.n(),
              s.p50(),
              s.p95(),
              s.p99(),
              s.mean(),
              s.max()));
    }
    md.append("\nConcurrent, ")
        .append(CLIENT_THREADS)
        .append(" client threads, ")
        .append(CONCURRENT_REQUESTS)
        .append(" requests per path:\n\n| Path | requests/s | seconds |\n|---|---|---|\n");
    for (Throughput t : throughput) {
      md.append(
          String.format(
              Locale.ROOT, "| %s | %.0f | %.2f |%n", t.path(), t.perSecond(), t.seconds()));
    }
    Path out = Path.of("target", "measurements", "cache-latency-" + runId + ".md");
    Files.createDirectories(out.getParent());
    Files.writeString(out, md.toString(), StandardCharsets.UTF_8);
    System.out.println("MEASUREMENT " + out.toAbsolutePath() + "\n" + md);
  }
}
