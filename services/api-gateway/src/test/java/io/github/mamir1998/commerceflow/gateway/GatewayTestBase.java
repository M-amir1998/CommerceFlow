package io.github.mamir1998.commerceflow.gateway;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;

import com.github.tomakehurst.wiremock.WireMockServer;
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
import org.junit.jupiter.api.BeforeEach;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Shared harness: the gateway on a real port in front of WireMock upstreams, with a test-only token
 * issuer (an RSA key generated per run). Subclasses check both what the client sees and what
 * reached upstream.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
abstract class GatewayTestBase {

  static final WireMockServer UPSTREAM =
      new WireMockServer(wireMockConfig().dynamicPort().bindAddress("127.0.0.1"));
  static final RSAKey KEY;
  static final int CLOSED_PORT;

  // Shared by every subclass (and Spring context) in this JVM; stopped when the JVM exits.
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

  static final HttpClient HTTP =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

  @LocalServerPort int port;

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry r) {
    r.add("OIDC_ISSUER_URI", GatewayTestBase::issuer);
    r.add("CATALOG_BASE_URL", UPSTREAM::baseUrl);
    r.add("ORDERS_BASE_URL", UPSTREAM::baseUrl);
    r.add("GATEWAY_RESPONSE_TIMEOUT", () -> "1s");
    r.add("MANAGEMENT_PORT", () -> "0");
  }

  static String issuer() {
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

  static String token(Consumer<JWTClaimsSet.Builder> customize) throws Exception {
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

  static String token() throws Exception {
    return token(c -> {});
  }

  HttpResponse<String> send(String method, String path, String body, String... headers)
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

  List<LoggedRequest> upstreamApiCalls() {
    return UPSTREAM.findAll(anyRequestedFor(anyUrl())).stream()
        .filter(r -> !r.getUrl().startsWith("/realms/"))
        .toList();
  }
}
