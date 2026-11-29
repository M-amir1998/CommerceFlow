package io.github.mamir1998.commerceflow.gateway;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

/**
 * The gateway on a real port in front of WireMock upstreams, with a test-only token issuer (an RSA
 * key generated per run). Each test checks both what the client sees and what reached upstream.
 */
// Edge behaviour without rate limiting; RateLimitIT covers the limiter with a real Redis.
@TestPropertySource(properties = "commerceflow.gateway.rate-limit.enabled=false")
class GatewayIT extends GatewayTestBase {

  @org.springframework.boot.test.web.server.LocalManagementPort int managementPort;

  @Test
  void publicCatalogIsRoutedWithAGeneratedRequestIdAndNoCookies() throws Exception {
    HttpResponse<String> r = send("GET", "/api/v1/products?page=0", null, "Cookie", "session=x");

    assertThat(r.statusCode()).isEqualTo(200);
    String id = r.headers().firstValue("X-Request-Id").orElseThrow();
    assertThat(id).matches("[0-9a-f-]{36}");
    LoggedRequest upstream = upstreamApiCalls().get(0);
    assertThat(upstream.getUrl()).isEqualTo("/api/v1/products?page=0");
    assertThat(upstream.getHeader("X-Request-Id")).isEqualTo(id);
    assertThat(upstream.containsHeader("Cookie")).isFalse();
  }

  @Test
  void aSafeClientRequestIdIsKeptAndAnUnsafeOneIsReplaced() throws Exception {
    HttpResponse<String> kept =
        send("GET", "/api/v1/products", null, "X-Request-Id", "client-1234");
    assertThat(kept.headers().firstValue("X-Request-Id")).hasValue("client-1234");

    HttpResponse<String> replaced =
        send("GET", "/api/v1/products", null, "X-Request-Id", "bad id with spaces and %0d%0a");
    assertThat(replaced.headers().firstValue("X-Request-Id").orElseThrow())
        .matches("[0-9a-f-]{36}");
    UPSTREAM.verify(
        getRequestedFor(urlPathEqualTo("/api/v1/products"))
            .withHeader("X-Request-Id", equalTo("client-1234")));
  }

  @Test
  void ordersNeedAValidTokenAtTheEdgeAndTheTokenIsForwarded() throws Exception {
    String body = "{\"items\":[{\"sku\":\"MUG-1\",\"quantity\":1}]}";
    HttpResponse<String> anonymous = send("POST", "/api/v1/orders", body);
    assertThat(anonymous.statusCode()).isEqualTo(401);
    assertThat(anonymous.headers().firstValue("X-Request-Id")).isPresent();

    for (String bad :
        List.of(
            token(c -> c.audience("other-api")),
            token(c -> c.issuer("http://127.0.0.1:1/realms/evil")),
            token(
                c ->
                    c.issueTime(Date.from(Instant.now().minusSeconds(900)))
                        .expirationTime(Date.from(Instant.now().minusSeconds(600)))))) {
      assertThat(
              send("POST", "/api/v1/orders", body, "Authorization", "Bearer " + bad).statusCode())
          .isEqualTo(401);
    }
    assertThat(upstreamApiCalls()).as("nothing reached the order service").isEmpty();

    String good = token();
    HttpResponse<String> placed =
        send(
            "POST",
            "/api/v1/orders",
            body,
            "Authorization",
            "Bearer " + good,
            "Idempotency-Key",
            "k-1",
            "Content-Type",
            "application/json");
    assertThat(placed.statusCode()).isEqualTo(202);
    UPSTREAM.verify(
        postRequestedFor(urlEqualTo("/api/v1/orders"))
            .withHeader("Authorization", equalTo("Bearer " + good))
            .withHeader("Idempotency-Key", equalTo("k-1")));
  }

  @Test
  void adminInternalAndActuatorRoutesAreNeverExposed() throws Exception {
    String good = token(c -> c.claim("realm_access", Map.of("roles", List.of("operations-admin"))));
    for (String path :
        List.of(
            "/api/v1/admin/products",
            "/api/v1/admin/orders/x/saga",
            "/internal/v1/reservations/x",
            "/actuator/env",
            "/actuator/gateway/routes",
            "/api/v1/orders/x/anything")) {
      assertThat(send("GET", path, null).statusCode()).as("anonymous %s", path).isEqualTo(401);
      assertThat(send("GET", path, null, "Authorization", "Bearer " + good).statusCode())
          .as("with a token %s", path)
          .isEqualTo(403);
    }
    // Writes to the catalog are not routed either.
    assertThat(
            send("POST", "/api/v1/products", "{}", "Authorization", "Bearer " + good).statusCode())
        .isEqualTo(403);
    assertThat(upstreamApiCalls()).isEmpty();
    assertThat(send("GET", "/readyz", null).statusCode()).isEqualTo(200);
    // Metrics only on the (unpublished) management port, never on the public one.
    assertThat(send("GET", "/actuator/prometheus", null).statusCode()).isEqualTo(404);
    HttpResponse<String> metrics =
        HTTP.send(
            HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + managementPort + "/actuator/prometheus"))
                .timeout(Duration.ofSeconds(10))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertThat(metrics.statusCode()).isEqualTo(200);
    assertThat(metrics.body()).contains("http_server_requests_seconds").doesNotContain("Bearer");
  }

  @Test
  void oversizedBodiesAreRejectedBeforeTheUpstream() throws Exception {
    String big = "{\"pad\":\"" + "x".repeat(70 * 1024) + "\"}";
    HttpResponse<String> r =
        send(
            "POST",
            "/api/v1/orders",
            big,
            "Authorization",
            "Bearer " + token(),
            "Content-Type",
            "application/json");

    assertThat(r.statusCode()).isEqualTo(413);
    assertThat(upstreamApiCalls()).isEmpty();
  }

  @Test
  void slowUpstreamGives504AndABrokenOneGives502AsProblemJson() throws Exception {
    UPSTREAM.stubFor(
        get(urlPathEqualTo("/api/v1/products/slow"))
            .willReturn(aResponse().withFixedDelay(3000).withBody("late")));
    UPSTREAM.stubFor(
        get(urlPathEqualTo("/api/v1/products/broken"))
            .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

    HttpResponse<String> slow = send("GET", "/api/v1/products/slow", null);
    assertThat(slow.statusCode()).isEqualTo(504);
    assertThat(slow.headers().firstValue("Content-Type")).hasValue("application/problem+json");
    assertThat(slow.body())
        .contains("\"status\":504")
        .contains(slow.headers().firstValue("X-Request-Id").orElseThrow())
        .doesNotContain("Exception")
        .doesNotContain("127.0.0.1");

    HttpResponse<String> broken = send("GET", "/api/v1/products/broken", null);
    assertThat(broken.statusCode()).isEqualTo(502);
    assertThat(broken.body()).doesNotContain("Exception");
  }

  @Test
  void errorClassificationMapsUnreachableTo503AndTimeoutTo504() {
    assertThat(
            UpstreamErrorHandler.statusFor(
                    new RuntimeException(
                        new java.net.ConnectException("Connection refused: " + CLOSED_PORT)))
                .value())
        .isEqualTo(503);
    assertThat(
            UpstreamErrorHandler.statusFor(
                    new RuntimeException(new java.util.concurrent.TimeoutException()))
                .value())
        .isEqualTo(504);
    assertThat(
            UpstreamErrorHandler.causeChain(
                new IllegalStateException(new java.net.ConnectException("10.0.0.5 refused"))))
        .isEqualTo("IllegalStateException <- ConnectException")
        .doesNotContain("10.0.0.5");
  }

  /**
   * Regression: outgoing connections must use the JVM resolver (30 s cache), not Reactor Netty's
   * TTL-honouring DNS cache, or a recreated container stays unreachable for up to 10 minutes.
   */
  @Test
  void upstreamAndJwksClientsUseTheJvmResolver(
      @org.springframework.beans.factory.annotation.Autowired
          List<org.springframework.cloud.gateway.config.HttpClientCustomizer> customizers) {
    reactor.netty.http.client.HttpClient client = reactor.netty.http.client.HttpClient.create();
    for (var c : customizers) {
      client = c.customize(client);
    }
    assertThat(client.configuration().resolver())
        .isSameAs(io.netty.resolver.DefaultAddressResolverGroup.INSTANCE);
    assertThat(
            DnsConfig.withJvmResolver(reactor.netty.http.client.HttpClient.create())
                .configuration()
                .resolver())
        .isSameAs(io.netty.resolver.DefaultAddressResolverGroup.INSTANCE);
  }
}
