package io.github.mamir1998.commerceflow.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The versioned realm import (deployment/keycloak/realm-commerceflow.json) on the real Keycloak
 * image, and a real service validating its tokens. Secrets are synthetic and set per run through
 * the realm's environment placeholders.
 */
class KeycloakRealmIT {

  private static final String ADMIN_SECRET = "synthetic-ci-admin-secret";
  private static final String CUSTOMER_SECRET = "synthetic-ci-customer-secret";
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final HttpClient HTTP =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

  @SuppressWarnings("resource")
  private static final GenericContainer<?> KEYCLOAK =
      new GenericContainer<>(DockerImageName.parse("quay.io/keycloak/keycloak:26.8.2"))
          .withExposedPorts(8080)
          .withCommand("start-dev", "--import-realm")
          .withEnv("KC_BOOTSTRAP_ADMIN_USERNAME", "kc-admin")
          .withEnv("KC_BOOTSTRAP_ADMIN_PASSWORD", "synthetic-kc-admin")
          .withEnv("KC_CI_ADMIN_SECRET", ADMIN_SECRET)
          .withEnv("KC_CI_CUSTOMER_SECRET", CUSTOMER_SECRET)
          .withEnv("KC_DEMO_CUSTOMER_PASSWORD", "synthetic-demo-customer")
          .withEnv("KC_DEMO_OPERATOR_PASSWORD", "synthetic-demo-operator")
          .withEnv("JAVA_OPTS_KC_HEAP", "-Xms256m -Xmx640m")
          .withCopyFileToContainer(
              MountableFile.forHostPath(
                  ServiceProcess.REPO.resolve("deployment/keycloak/realm-commerceflow.json")),
              "/opt/keycloak/data/import/realm-commerceflow.json")
          .waitingFor(
              Wait.forHttp("/realms/commerceflow/.well-known/openid-configuration")
                  .forPort(8080)
                  .withStartupTimeout(Duration.ofMinutes(4)));

  private static PostgreSQLContainer postgres;
  private static ServiceProcess product;

  @BeforeAll
  static void start() throws Exception {
    postgres = Platform.postgresWithServiceDatabases();
    postgres.start();
    KEYCLOAK.start();
    product =
        ServiceProcess.launch(
            "product-keycloak",
            "product-service",
            ServiceProcess.freePort(),
            Map.of(
                "CATALOG_DB_URL", Platform.jdbc(postgres, "catalog"),
                "CATALOG_DB_PASSWORD", "synthetic-catalog",
                "OIDC_ISSUER_URI", issuer()));
    product.awaitReady();
  }

  @AfterAll
  static void stop() {
    if (product != null) {
      product.close();
    }
    KEYCLOAK.stop();
    if (postgres != null) {
      postgres.stop();
    }
  }

  private static String issuer() {
    return "http://127.0.0.1:" + KEYCLOAK.getMappedPort(8080) + "/realms/commerceflow";
  }

  private static HttpResponse<String> tokenRequest(Map<String, String> form) throws Exception {
    String body =
        form.entrySet().stream()
            .map(
                e ->
                    URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8)
                        + "="
                        + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
            .collect(Collectors.joining("&"));
    return HTTP.send(
        HttpRequest.newBuilder(URI.create(issuer() + "/protocol/openid-connect/token"))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private static String clientToken(String clientId, String secret) throws Exception {
    HttpResponse<String> r =
        tokenRequest(
            Map.of(
                "grant_type",
                "client_credentials",
                "client_id",
                clientId,
                "client_secret",
                secret));
    assertThat(r.statusCode()).as("token for %s", clientId).isEqualTo(200);
    return JSON.readTree(r.body()).get("access_token").asString();
  }

  private static JsonNode claims(String token) {
    String payload = token.split("\\.")[1];
    return JSON.readTree(Base64.getUrlDecoder().decode(payload));
  }

  private static int status(String method, String path, String body, String token)
      throws Exception {
    HttpRequest.Builder b =
        HttpRequest.newBuilder(URI.create(product.base() + path))
            .timeout(Duration.ofSeconds(20))
            .header("Content-Type", "application/json")
            .method(
                method,
                body == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body));
    if (token != null) {
      b.header("Authorization", "Bearer " + token);
    }
    return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString()).statusCode();
  }

  @Test
  void clientCredentialTokensCarryIssuerAudienceAndExactlyTheConfiguredRoles() throws Exception {
    JsonNode admin = claims(clientToken("commerceflow-ci-admin", ADMIN_SECRET));
    JsonNode customer = claims(clientToken("commerceflow-ci-customer", CUSTOMER_SECRET));

    assertThat(admin.get("iss").asString()).isEqualTo(issuer());
    assertThat(admin.get("aud").asString()).isEqualTo("commerceflow-api");
    assertThat(roles(admin))
        .containsExactlyInAnyOrder("catalog-admin", "inventory-admin", "operations-admin");
    assertThat(roles(customer)).containsExactly("customer");
    assertThat(admin.get("exp").asLong() - admin.get("iat").asLong()).isEqualTo(300);
  }

  @Test
  void wrongSecretsAndDisabledGrantsAreRefused() throws Exception {
    assertThat(
            tokenRequest(
                    Map.of(
                        "grant_type", "client_credentials",
                        "client_id", "commerceflow-ci-admin",
                        "client_secret", "not-the-secret"))
                .statusCode())
        .isEqualTo(401);
    // The public client has no password grant (direct access grants disabled).
    assertThat(
            tokenRequest(
                    Map.of(
                        "grant_type", "password",
                        "client_id", "commerceflow-web",
                        "username", "demo-customer",
                        "password", "synthetic-demo-customer"))
                .statusCode())
        .isEqualTo(400);
    // The public client cannot use client credentials either.
    assertThat(
            tokenRequest(
                    Map.of("grant_type", "client_credentials", "client_id", "commerceflow-web"))
                .statusCode())
        .isIn(400, 401);
  }

  @Test
  void aServiceAcceptsRealTokensByRoleAndRejectsTamperedOnes() throws Exception {
    String admin = clientToken("commerceflow-ci-admin", ADMIN_SECRET);
    String customer = clientToken("commerceflow-ci-customer", CUSTOMER_SECRET);
    String body =
        "{\"sku\":\"KC-1\",\"name\":\"Keycloak mug\",\"price\":{\"amountMinor\":999,\"currency\":\"EUR\"}}";

    assertThat(status("POST", "/api/v1/admin/products", body, null)).isEqualTo(401);
    assertThat(status("POST", "/api/v1/admin/products", body, customer)).isEqualTo(403);
    assertThat(status("POST", "/api/v1/admin/products", body, admin)).isEqualTo(201);
    assertThat(status("GET", "/api/v1/products", null, null)).isEqualTo(200);

    // Same header and signature, payload edited to claim other roles: the signature no longer
    // matches.
    String[] parts = customer.split("\\.");
    String forgedPayload =
        Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString(
                new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8)
                    .replace("\"customer\"", "\"catalog-admin\"")
                    .getBytes(StandardCharsets.UTF_8));
    String tampered = parts[0] + "." + forgedPayload + "." + parts[2];
    assertThat(status("GET", "/api/v1/admin/products", null, tampered)).isEqualTo(401);
  }

  private static List<String> roles(JsonNode claims) {
    List<String> roles = new ArrayList<>();
    claims.get("realm_access").get("roles").forEach(r -> roles.add(r.asString()));
    return roles;
  }
}
