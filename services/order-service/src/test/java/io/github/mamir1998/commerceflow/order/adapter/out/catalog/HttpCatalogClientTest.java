package io.github.mamir1998.commerceflow.order.adapter.out.catalog;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.WireMockServer;
import io.github.mamir1998.commerceflow.order.application.CatalogPort.CatalogUnavailableException;
import io.github.mamir1998.commerceflow.order.application.CatalogPort.PriceQuote;
import io.github.mamir1998.commerceflow.order.domain.Money;
import io.github.mamir1998.commerceflow.order.domain.Sku;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The catalog HTTP client against a fake product-service (WireMock): timeouts and failures. */
class HttpCatalogClientTest {

  private static WireMockServer catalog;
  private HttpCatalogClient client;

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
    // A realistic read timeout for the normal cases. A 300 ms one made the first (cold-JVM) test
    // flaky: the timeout fired while Jackson was still loading during the body read.
    client =
        new HttpCatalogClient(
            URI.create(catalog.baseUrl()), Duration.ofMillis(500), Duration.ofSeconds(2));
  }

  @Test
  void mapsKnownProductsAndToleratesUnknownFields() {
    catalog.stubFor(
        get(urlPathEqualTo("/api/v1/products/lookup"))
            .withQueryParam("skus", equalTo("LAMP-1,MUG-1"))
            .willReturn(
                aResponse()
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        """
                        {"items": [
                          {"id": "x", "sku": "MUG-1", "name": "Mug", "status": "ACTIVE", "version": 4,
                           "price": {"amountMinor": 1299, "currency": "EUR"}, "futureField": true},
                          {"sku": "LAMP-1", "status": "INACTIVE", "version": 1,
                           "price": {"amountMinor": 3999, "currency": "EUR"}}
                        ]}
                        """)));

    Map<Sku, PriceQuote> quotes = client.quote(List.of(Sku.of("LAMP-1"), Sku.of("MUG-1")));

    assertThat(quotes).hasSize(2);
    assertThat(quotes.get(Sku.of("MUG-1")).price()).isEqualTo(Money.ofMinor(1299, "EUR"));
    assertThat(quotes.get(Sku.of("MUG-1")).active()).isTrue();
    assertThat(quotes.get(Sku.of("MUG-1")).version()).isEqualTo(4);
    assertThat(quotes.get(Sku.of("LAMP-1")).active()).isFalse();
  }

  @Test
  void serverErrorsBecomeCatalogUnavailable() {
    catalog.stubFor(
        get(urlPathEqualTo("/api/v1/products/lookup")).willReturn(aResponse().withStatus(503)));

    assertThatThrownBy(() -> client.quote(List.of(Sku.of("MUG-1"))))
        .isInstanceOf(CatalogUnavailableException.class);
  }

  @Test
  void slowResponsesHitTheReadTimeoutInsteadOfHanging() {
    catalog.stubFor(
        get(urlPathEqualTo("/api/v1/products/lookup"))
            .willReturn(aResponse().withFixedDelay(2_000).withBody("{\"items\": []}")));
    HttpCatalogClient impatient =
        new HttpCatalogClient(
            URI.create(catalog.baseUrl()), Duration.ofMillis(500), Duration.ofMillis(300));

    long start = System.nanoTime();
    assertThatThrownBy(() -> impatient.quote(List.of(Sku.of("MUG-1"))))
        .isInstanceOf(CatalogUnavailableException.class);
    assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(1_500));
  }

  @Test
  void malformedBodiesBecomeCatalogUnavailable() {
    catalog.stubFor(
        get(urlPathEqualTo("/api/v1/products/lookup"))
            .willReturn(
                aResponse()
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        "{\"items\": [{\"sku\": \"bad sku!\", \"version\": 1,"
                            + " \"price\": {\"amountMinor\": 1, \"currency\": \"EUR\"}}]}")));

    assertThatThrownBy(() -> client.quote(List.of(Sku.of("MUG-1"))))
        .isInstanceOf(CatalogUnavailableException.class);
  }

  @Test
  void connectionRefusedBecomesCatalogUnavailable() {
    HttpCatalogClient nowhere =
        new HttpCatalogClient(
            URI.create("http://127.0.0.1:9"), Duration.ofMillis(300), Duration.ofMillis(300));
    assertThatThrownBy(() -> nowhere.quote(List.of(Sku.of("MUG-1"))))
        .isInstanceOf(CatalogUnavailableException.class);
  }
}
