package io.github.mamir1998.commerceflow.gateway;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The gateway on a real port in front of WireMock upstreams, with a test-only token issuer (an RSA
 * key generated per run). Each test checks both what the client sees and what reached upstream.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GatewayIT {

  private static final WireMockServer UPSTREAM =
      new WireMockServer(wireMockConfig().dynamicPort().bindAddress("127.0.0.1"));
  private static final RSAKey KEY;
  private static final int CLOSED_PORT;

  static {
    UPSTREAM.start();
    try {
      KEY = new RSAKeyGenerator(2048).keyID("gw-test").generate();
      try (ServerSocket s = new ServerSocket(0)) {
        CLOSED_PORT = s.getLocalPort();
      }
    } catch (Exception e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  private static final HttpClient HTTP =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

  @LocalServerPort int port;

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry r) {
    r.add("OIDC_ISSUER_URI", GatewayIT::issuer);
    r.add("CATALOG_BASE_URL", UPSTREAM::baseUrl);
    r.add("ORDERS_BASE_URL", UPSTREAM::baseUrl);
    r.add("GATEWAY_RESPONSE_TIMEOUT", () -> "1s");
  }

  @AfterAll
  static void stopUpstream() {
    UPSTREAM.stop();
  }

  private static String issuer() {
    return UPSTREAM.baseUrl() + "/realms/test";
  }

  @BeforeEach
  void stubs() {
    UPSTREAM.resetAll();
    UPSTREAM.stubFor(
        get(urlEqualTo("/realms/test/.well-known/openid-configuration"))
            .willReturn(
                aResponse()
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        "{\"issuer\":\""
                            + issuer()
                            + "\",\"jwks_uri\":\""
                            + issuer()
                            + "/certs\",\"subject_types_supported\":[\"public\"]}")));
    UPSTREAM.stubFor(
        get(urlEqualTo("/realms/test/certs"))
            .willReturn(
                aResponse()
                    .withHeader("Content-Type", "application/json")
                    .withBody(new JWKSet(KEY.toPublicJWK()).toString())));
    UPSTREAM.stubFor(
        get(urlPathEqualTo("/api/v1/products"))
            .willReturn(aResponse().withHeader("Content-Type", "application/json").withBody("[]")));
    UPSTREAM.stubFor(
        post(urlEqualTo("/api/v1/orders"))
            .willReturn(aResponse().withStatus(202).withBody("{\"id\":\"o-1\"}")));
  }

  private static String token(Consumer<JWTClaimsSet.Builder> customize) throws Exception {
    JWTClaimsSet.Builder c =
        new JWTClaimsSet.Builder()
            .issuer(issuer())
            .subject("alice")
            .audience("commerceflow-api")
            .issueTime(new Date())
            .expirationTime(Date.from(Instant.now().plusSeconds(300)))
            .claim("realm_access", Map.of("roles", List.of("customer")));
    customize.accept(c);
    SignedJWT jwt =
        new SignedJWT(
            new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("gw-test").build(), c.build());
    jwt.sign(new RSASSASigner(KEY));
    return jwt.serialize();
  }

  private static String token() throws Exception {
    return token(c -> {});
  }

  private HttpResponse<String> send(String method, String path, String body, String... headers)
      throws Exception {
    HttpRequest.Builder b =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(10))
            .method(
                method,
                body == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body));
    if (headers.length > 0) {
      b.headers(headers);
    }
    return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
  }

  private List<LoggedRequest> upstreamApiCalls() {
    return UPSTREAM.findAll(anyRequestedFor(anyUrl())).stream()
        .filter(r -> !r.getUrl().startsWith("/realms/"))
        .toList();
  }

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
    assertThat(send("GET", "/actuator/health/readiness", null).statusCode()).isEqualTo(200);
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
  }
}
