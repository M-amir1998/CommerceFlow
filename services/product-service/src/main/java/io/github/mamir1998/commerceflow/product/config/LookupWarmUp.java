package io.github.mamir1998.commerceflow.product.config;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.web.server.WebServer;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ApplicationContext;
import org.springframework.stereotype.Component;

/**
 * Sends a few price lookups for an unknown SKU to this service's own HTTP port before it reports
 * ready. Spring marks the application ready only after the runners, so readiness (and with it the
 * first real traffic) waits for this.
 *
 * <p>Why: the first lookup of a fresh process initializes the dispatcher, the security filters,
 * Jackson, the Hibernate query and the remaining pool connections, all in interpreted code.
 * Measured in the Compose stack (one CPU): a single cold lookup took 1.1 s, and 20 concurrent cold
 * lookups 3.4 to 4.0 s, beyond the order service's 2 s read timeout. The first checkout burst after
 * a start then timed out, opened the order service's circuit breaker and was refused with 503. Warm
 * lookups take about 13 ms.
 *
 * <p>Best effort and bounded: failures are logged and never fail the start, and the warm-up stops
 * at its time budget. The requests read nothing (the SKU does not exist) and show up in the HTTP
 * metrics like any other request. A budget of zero turns it off.
 */
@Component
class LookupWarmUp implements ApplicationRunner {

  private static final Logger log = LoggerFactory.getLogger(LookupWarmUp.class);
  static final String PATH = "/api/v1/products/lookup?skus=WARMUP-0";

  private final ApplicationContext context;
  private final Duration budget;
  private volatile Result result = new Result(0, 0);

  /** Outcome of the last run, for tests and diagnostics. */
  record Result(int ok, int failed) {}

  Result result() {
    return result;
  }

  LookupWarmUp(
      ApplicationContext context,
      @Value("${commerceflow.catalog.warm-up-budget:20s}") Duration budget) {
    this.context = context;
    this.budget = budget;
  }

  @Override
  public void run(ApplicationArguments args) {
    if (budget.isZero() || !(context instanceof WebServerApplicationContext web)) {
      return; // disabled, or no real server (mock web environment in tests)
    }
    WebServer server = web.getWebServer();
    if (server == null) {
      return;
    }
    URI uri = URI.create("http://127.0.0.1:" + server.getPort() + PATH);
    long start = System.nanoTime();
    long deadline = start + budget.toNanos();
    HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    int ok = 0;
    int failed = 0;
    // Sequential first (one-time initialization), then concurrent rounds that match a checkout
    // burst (Tomcat threads, every pool connection, the JIT on the hot path).
    int[] rounds = {1, 1, 1, 8, 8, 8};
    for (int size : rounds) {
      if (System.nanoTime() > deadline) {
        break;
      }
      List<CompletableFuture<HttpResponse<Void>>> calls = new ArrayList<>(size);
      for (int i = 0; i < size; i++) {
        calls.add(
            http.sendAsync(
                HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofNanos(Math.max(1, deadline - System.nanoTime())))
                    .GET()
                    .build(),
                HttpResponse.BodyHandlers.discarding()));
      }
      for (CompletableFuture<HttpResponse<Void>> call : calls) {
        try {
          if (call.join().statusCode() == 200) {
            ok++;
          } else {
            failed++;
          }
        } catch (RuntimeException e) {
          failed++;
        }
      }
    }
    result = new Result(ok, failed);
    log.info(
        "Lookup warm-up: {} ok, {} failed in {} ms",
        ok,
        failed,
        Duration.ofNanos(System.nanoTime() - start).toMillis());
  }
}
