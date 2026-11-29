package io.github.mamir1998.commerceflow.order.adapter.out.catalog;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.github.tomakehurst.wiremock.WireMockServer;
import io.github.mamir1998.commerceflow.order.application.CatalogPort;
import io.github.mamir1998.commerceflow.order.application.CatalogPort.CatalogUnavailableException;
import io.github.mamir1998.commerceflow.order.domain.Sku;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The circuit breaker and bulkhead around the real HTTP client (WireMock as the catalog): a failing
 * catalog stops being called, recovery closes the breaker, and excess concurrency is rejected
 * immediately without ever reaching the catalog.
 */
class ResilientCatalogPortTest {

  private static final List<Sku> SKUS = List.of(Sku.of("MUG-1"));
  private static final String OK_BODY =
      """
      {"items":[{"sku":"MUG-1","price":{"amountMinor":1299,"currency":"EUR"},
                 "status":"ACTIVE","version":0}]}
      """;

  private static WireMockServer catalog;
  private CircuitBreaker breaker;
  private final List<String> transitions = new ArrayList<>();

  @BeforeAll
  static void startServer() {
    catalog = new WireMockServer(wireMockConfig().dynamicPort().bindAddress("127.0.0.1"));
    catalog.start();
  }

  @AfterAll
  static void stopServer() {
    catalog.stop();
  }

  @BeforeEach
  void setUp() {
    catalog.resetAll();
    transitions.clear();
    breaker =
        CircuitBreaker.of(
            "catalog",
            CircuitBreakerConfig.custom()
                .slidingWindowSize(10)
                .minimumNumberOfCalls(5)
                .failureRateThreshold(50)
                .waitDurationInOpenState(Duration.ofMillis(300))
                .permittedNumberOfCallsInHalfOpenState(2)
                .build());
    breaker
        .getEventPublisher()
        .onStateTransition(e -> transitions.add(e.getStateTransition().name()));
  }

  private CatalogPort port(int maxConcurrent) {
    return new ResilientCatalogPort(
        new HttpCatalogClient(
            URI.create(catalog.baseUrl()), Duration.ofMillis(500), Duration.ofSeconds(2)),
        breaker,
        Bulkhead.of(
            "catalog",
            BulkheadConfig.custom()
                .maxConcurrentCalls(maxConcurrent)
                .maxWaitDuration(Duration.ZERO)
                .build()));
  }

  private static void catalogAnswers(int status, String body, int delayMillis) {
    catalog.stubFor(
        get(urlPathEqualTo("/api/v1/products/lookup"))
            .willReturn(
                aResponse()
                    .withStatus(status)
                    .withHeader("Content-Type", "application/json")
                    .withBody(body)
                    .withFixedDelay(delayMillis)));
  }

  private static int catalogCalls() {
    return catalog
        .countRequestsMatching(getRequestedFor(urlPathEqualTo("/api/v1/products/lookup")).build())
        .getCount();
  }

  @Test
  void aFailingCatalogOpensTheBreakerAndIsNoLongerCalled() {
    CatalogPort port = port(16);
    catalogAnswers(500, "{}", 0);

    for (int i = 0; i < 5; i++) {
      assertThatThrownBy(() -> port.quote(SKUS)).isInstanceOf(CatalogUnavailableException.class);
    }
    assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.OPEN);
    assertThat(catalogCalls()).isEqualTo(5);

    for (int i = 0; i < 20; i++) {
      assertThatThrownBy(() -> port.quote(SKUS))
          .isInstanceOf(CatalogUnavailableException.class)
          .hasMessageContaining("circuit breaker is open")
          .extracting(e -> ((CatalogUnavailableException) e).retryAfterSeconds())
          .as("Retry-After: the 300 ms open period, rounded up to whole seconds")
          .isEqualTo(1L);
    }
    assertThat(catalogCalls()).as("open: no request reaches the catalog").isEqualTo(5);
    assertThat(transitions).containsExactly("CLOSED_TO_OPEN");
  }

  @Test
  void anOpenBreakerTellsTheClientToRetryAfterItsOpenPeriod() {
    CircuitBreaker slow =
        CircuitBreaker.of(
            "catalog",
            CircuitBreakerConfig.custom().waitDurationInOpenState(Duration.ofSeconds(15)).build());
    slow.transitionToOpenState();
    CatalogPort port =
        new ResilientCatalogPort(
            new HttpCatalogClient(
                URI.create(catalog.baseUrl()), Duration.ofMillis(500), Duration.ofSeconds(2)),
            slow,
            Bulkhead.ofDefaults("catalog"));

    assertThatThrownBy(() -> port.quote(SKUS))
        .isInstanceOf(CatalogUnavailableException.class)
        .extracting(e -> ((CatalogUnavailableException) e).retryAfterSeconds())
        .isEqualTo(15L);
    assertThat(catalogCalls()).isZero();
  }

  @Test
  void aRecoveredCatalogClosesTheBreakerAfterTheOpenPeriod() {
    CatalogPort port = port(16);
    catalogAnswers(500, "{}", 0);
    for (int i = 0; i < 5; i++) {
      assertThatThrownBy(() -> port.quote(SKUS)).isInstanceOf(CatalogUnavailableException.class);
    }

    catalog.resetAll();
    catalogAnswers(200, OK_BODY, 0);
    await()
        .atMost(Duration.ofSeconds(5))
        .pollInterval(Duration.ofMillis(100))
        .until(
            () -> {
              try {
                return port.quote(SKUS).containsKey(Sku.of("MUG-1"))
                    && breaker.getState() == CircuitBreaker.State.CLOSED;
              } catch (CatalogUnavailableException stillOpen) {
                return false;
              }
            });
    assertThat(transitions)
        .containsExactly("CLOSED_TO_OPEN", "OPEN_TO_HALF_OPEN", "HALF_OPEN_TO_CLOSED");
  }

  @Test
  void lookupsBeyondTheBulkheadAreRejectedAtOnceAndNeverReachTheCatalog() throws Exception {
    CatalogPort port = port(2);
    catalogAnswers(200, OK_BODY, 800);

    try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
      CountDownLatch started = new CountDownLatch(2);
      List<Future<Map<Sku, CatalogPort.PriceQuote>>> slow = new ArrayList<>();
      for (int i = 0; i < 2; i++) {
        slow.add(
            pool.submit(
                () -> {
                  started.countDown();
                  return port.quote(SKUS);
                }));
      }
      assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
      await().atMost(Duration.ofSeconds(5)).until(() -> catalogCalls() == 2);

      long start = System.nanoTime();
      assertThatThrownBy(() -> port.quote(SKUS))
          .isInstanceOf(CatalogUnavailableException.class)
          .hasMessageContaining("Too many concurrent")
          .extracting(e -> ((CatalogUnavailableException) e).retryAfterSeconds())
          .isEqualTo(1L);
      assertThat(Duration.ofNanos(System.nanoTime() - start))
          .as("rejected without waiting for the slow catalog")
          .isLessThan(Duration.ofMillis(200));

      for (Future<Map<Sku, CatalogPort.PriceQuote>> f : slow) {
        assertThat(f.get(5, TimeUnit.SECONDS)).containsKey(Sku.of("MUG-1"));
      }
    }
    assertThat(catalogCalls()).isEqualTo(2);
    assertThat(breaker.getState())
        .as("bulkhead rejections are not catalog failures")
        .isEqualTo(CircuitBreaker.State.CLOSED);
  }
}
