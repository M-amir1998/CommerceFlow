package io.github.mamir1998.commerceflow.order.adapter.out.catalog;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.github.mamir1998.commerceflow.order.application.CatalogPort;
import io.github.mamir1998.commerceflow.order.domain.Money;
import io.github.mamir1998.commerceflow.order.domain.Sku;
import io.micrometer.observation.ObservationRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * Calls product-service's batch lookup ({@code GET /api/v1/products/lookup?skus=...}) with a
 * connect timeout and a read timeout, so one slow catalog response is bounded and never blocks a
 * checkout request indefinitely. It is called outside any database transaction.
 *
 * <p>The request is a safe, idempotent read, but it is deliberately <em>not</em> retried here: the
 * client's request to the order service is itself retryable (Idempotency-Key), and stacked retries
 * multiply load exactly when the catalog is struggling.
 *
 * <p>Tolerant reader: unknown response fields are ignored, so the catalog can add fields without
 * breaking this client.
 */
public class HttpCatalogClient implements CatalogPort {

  private final RestClient http;

  public HttpCatalogClient(URI baseUrl, Duration connectTimeout, Duration readTimeout) {
    this(baseUrl, connectTimeout, readTimeout, ObservationRegistry.NOOP);
  }

  /**
   * @param observations records a client span and the {@code http.client.requests} metric per call,
   *     and propagates the trace context to the catalog
   */
  public HttpCatalogClient(
      URI baseUrl,
      Duration connectTimeout,
      Duration readTimeout,
      ObservationRegistry observations) {
    HttpClient jdk = HttpClient.newBuilder().connectTimeout(connectTimeout).build();
    JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(jdk);
    factory.setReadTimeout(readTimeout);
    this.http =
        RestClient.builder()
            .baseUrl(baseUrl.toString())
            .requestFactory(factory)
            .observationRegistry(observations)
            .build();
  }

  @JsonIgnoreProperties(ignoreUnknown = true)
  record LookupResponse(List<ProductView> items) {}

  @JsonIgnoreProperties(ignoreUnknown = true)
  record ProductView(String sku, PriceView price, String status, long version) {}

  @JsonIgnoreProperties(ignoreUnknown = true)
  record PriceView(long amountMinor, String currency) {}

  @Override
  public Map<Sku, PriceQuote> quote(List<Sku> skus) {
    String joined = skus.stream().map(Sku::value).collect(Collectors.joining(","));
    LookupResponse response;
    try {
      response =
          http.get()
              .uri(uri -> uri.path("/api/v1/products/lookup").queryParam("skus", joined).build())
              .retrieve()
              .body(LookupResponse.class);
    } catch (RestClientException e) {
      // Covers timeouts, refused connections, 4xx/5xx and unreadable bodies alike.
      throw new CatalogUnavailableException("Catalog lookup failed", e);
    }
    if (response == null || response.items() == null) {
      throw new CatalogUnavailableException("Catalog returned an empty body", null);
    }
    Map<Sku, PriceQuote> quotes = new HashMap<>();
    for (ProductView p : response.items()) {
      try {
        Sku sku = Sku.of(p.sku());
        quotes.put(
            sku,
            new PriceQuote(
                sku,
                Money.ofMinor(p.price().amountMinor(), p.price().currency()),
                p.version(),
                "ACTIVE".equals(p.status())));
      } catch (RuntimeException malformed) {
        throw new CatalogUnavailableException("Catalog returned an invalid product", malformed);
      }
    }
    return quotes;
  }
}
