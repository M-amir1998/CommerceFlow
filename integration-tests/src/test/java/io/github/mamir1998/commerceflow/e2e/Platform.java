package io.github.mamir1998.commerceflow.e2e;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * The whole platform for end-to-end tests: PostgreSQL with every service database (created by the
 * real init script), one Kafka broker with the real topics, a test-only OIDC issuer, and the five
 * service jars running as separate processes. Everything is synthetic and local; tokens are signed
 * with a key generated for this run only.
 */
final class Platform implements AutoCloseable {

  static final String ISSUER_PATH = "/realms/e2e";
  private static final Path REPO = Path.of("..").toAbsolutePath().normalize();
  private static final String VERSION = "0.1.0-SNAPSHOT";

  final PostgreSQLContainer postgres;
  final KafkaContainer kafka;
  final WireMockServer issuer;
  private final RSAKey signingKey;
  private final Map<String, Process> processes = new HashMap<>();
  final Map<String, Integer> ports = new HashMap<>();
  private final Path logs = Path.of("target", "e2e-logs");

  Platform() throws Exception {
    Files.createDirectories(logs);
    postgres =
        new PostgreSQLContainer(DockerImageName.parse("postgres:18.7-alpine3.24"))
            .withDatabaseName("postgres")
            .withUsername("cf_admin")
            .withPassword("synthetic-admin")
            .withEnv("CATALOG_DB_PASSWORD", "synthetic-catalog")
            .withEnv("INVENTORY_DB_PASSWORD", "synthetic-inventory")
            .withEnv("ORDERS_DB_PASSWORD", "synthetic-orders")
            .withEnv("PAYMENTS_DB_PASSWORD", "synthetic-payments")
            .withEnv("NOTIFICATIONS_DB_PASSWORD", "synthetic-notifications")
            .withCopyFileToContainer(
                MountableFile.forHostPath(
                    REPO.resolve(
                        "deployment/compose/postgres/init/01-create-service-databases.sh")),
                "/docker-entrypoint-initdb.d/01-create-service-databases.sh");
    kafka = new KafkaContainer(DockerImageName.parse("apache/kafka:4.2.2"));
    postgres.start();
    kafka.start();
    createTopics();

    signingKey = new RSAKeyGenerator(2048).keyID("e2e-" + Instant.now().toEpochMilli()).generate();
    issuer = new WireMockServer(wireMockConfig().dynamicPort().bindAddress("127.0.0.1"));
    issuer.start();
    String issuerUri = issuerUri();
    issuer.stubFor(
        get(urlEqualTo(ISSUER_PATH + "/.well-known/openid-configuration"))
            .willReturn(
                aResponse()
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        "{\"issuer\":\""
                            + issuerUri
                            + "\",\"jwks_uri\":\""
                            + issuerUri
                            + "/protocol/openid-connect/certs\",\"subject_types_supported\":[\"public\"],"
                            + "\"id_token_signing_alg_values_supported\":[\"RS256\"]}")));
    issuer.stubFor(
        get(urlEqualTo(ISSUER_PATH + "/protocol/openid-connect/certs"))
            .willReturn(
                aResponse()
                    .withHeader("Content-Type", "application/json")
                    .withBody(new JWKSet(signingKey.toPublicJWK()).toString())));

    for (String service : List.of("product", "inventory", "payment", "order", "notification")) {
      ports.put(service, freePort());
    }
    start(
        "product",
        "product-service",
        Map.of("CATALOG_DB_URL", jdbc("catalog"), "CATALOG_DB_PASSWORD", "synthetic-catalog"));
    start(
        "inventory",
        "inventory-service",
        Map.of(
            "INVENTORY_DB_URL", jdbc("inventory"), "INVENTORY_DB_PASSWORD", "synthetic-inventory"));
    start(
        "payment",
        "payment-service",
        Map.of(
            "PAYMENTS_DB_URL",
            jdbc("payments"),
            "PAYMENTS_DB_PASSWORD",
            "synthetic-payments",
            // Faster reconciliation so the unknown-outcome scenario resolves in seconds.
            "COMMERCEFLOW_PAYMENTS_BACKOFF_BASE",
            "PT0.2S",
            "COMMERCEFLOW_PAYMENTS_BACKOFF_MAX",
            "PT1S",
            "COMMERCEFLOW_PAYMENTS_ESCALATE_AFTER_ATTEMPTS",
            "3",
            "COMMERCEFLOW_PAYMENTS_RECONCILE_INTERVAL",
            "PT0.5S"));
    start(
        "order",
        "order-service",
        Map.of(
            "ORDERS_DB_URL",
            jdbc("orders"),
            "ORDERS_DB_PASSWORD",
            "synthetic-orders",
            "CATALOG_BASE_URL",
            base("product"),
            "OIDC_ISSUER_URI",
            issuerUri));
    start(
        "notification",
        "notification-worker",
        Map.of(
            "NOTIFICATIONS_DB_URL",
            jdbc("notifications"),
            "NOTIFICATIONS_DB_PASSWORD",
            "synthetic-notifications"));
    for (String service : ports.keySet()) {
      awaitReady(service);
    }
  }

  String base(String service) {
    return "http://127.0.0.1:" + ports.get(service);
  }

  String issuerUri() {
    return "http://127.0.0.1:" + issuer.port() + ISSUER_PATH;
  }

  /** A signed access token as Keycloak would issue it (issuer, audience, realm roles). */
  String token(String subject, String... roles) {
    try {
      JWTClaimsSet claims =
          new JWTClaimsSet.Builder()
              .issuer(issuerUri())
              .subject(subject)
              .audience("commerceflow-api")
              .issueTime(new Date())
              .expirationTime(Date.from(Instant.now().plusSeconds(600)))
              .claim("realm_access", Map.of("roles", List.of(roles)))
              .build();
      SignedJWT jwt =
          new SignedJWT(
              new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signingKey.getKeyID()).build(),
              claims);
      jwt.sign(new RSASSASigner(signingKey));
      return jwt.serialize();
    } catch (JOSEException e) {
      throw new IllegalStateException(e);
    }
  }

  private String jdbc(String database) {
    return "jdbc:postgresql://"
        + postgres.getHost()
        + ":"
        + postgres.getMappedPort(5432)
        + "/"
        + database;
  }

  private void createTopics() throws Exception {
    List<NewTopic> topics = new ArrayList<>();
    for (String t :
        List.of(
            "inventory.commands",
            "inventory.events",
            "payment.commands",
            "payment.events",
            "order.events")) {
      topics.add(new NewTopic(t, 3, (short) 1));
      topics.add(new NewTopic(t + ".dlq", 1, (short) 1));
    }
    try (Admin admin =
        Admin.create(
            Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers()))) {
      admin.createTopics(topics).all().get();
    }
  }

  private void start(String name, String module, Map<String, String> env) throws IOException {
    Path jar =
        REPO.resolve("services")
            .resolve(module)
            .resolve("target")
            .resolve(module + "-" + VERSION + ".jar");
    if (!Files.exists(jar)) {
      throw new IllegalStateException("Build the services first (./mvnw package): missing " + jar);
    }
    Path java = Path.of(System.getProperty("java.home"), "bin", "java");
    ProcessBuilder pb =
        new ProcessBuilder(java.toString(), "-Xmx256m", "-XX:+UseSerialGC", "-jar", jar.toString());
    pb.environment().putAll(env);
    pb.environment().put("SERVER_PORT", Integer.toString(ports.get(name)));
    pb.environment().put("KAFKA_BOOTSTRAP_SERVERS", kafka.getBootstrapServers());
    pb.redirectErrorStream(true);
    pb.redirectOutput(logs.resolve(name + ".log").toFile());
    processes.put(name, pb.start());
  }

  private void awaitReady(String service) throws InterruptedException {
    HttpClient http = HttpClient.newHttpClient();
    long deadline = System.nanoTime() + Duration.ofSeconds(120).toNanos();
    while (System.nanoTime() < deadline) {
      if (!processes.get(service).isAlive()) {
        throw new IllegalStateException(
            service + " exited; see target/e2e-logs/" + service + ".log");
      }
      try {
        HttpResponse<String> r =
            http.send(
                HttpRequest.newBuilder(URI.create(base(service) + "/actuator/health/readiness"))
                    .build(),
                HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() == 200) {
          return;
        }
      } catch (IOException notYet) {
        // not listening yet
      }
      Thread.sleep(500);
    }
    throw new IllegalStateException(
        service + " not ready in time; see target/e2e-logs/" + service + ".log");
  }

  private static int freePort() throws IOException {
    try (ServerSocket socket = new ServerSocket(0)) {
      return socket.getLocalPort();
    }
  }

  @Override
  public void close() {
    processes.values().forEach(Process::destroy);
    for (Process p : processes.values()) {
      try {
        if (!p.waitFor(
            java.util.concurrent.TimeUnit.SECONDS.toMillis(20),
            java.util.concurrent.TimeUnit.MILLISECONDS)) {
          p.destroyForcibly();
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        p.destroyForcibly();
      }
    }
    if (issuer != null) {
      issuer.stop();
    }
    kafka.stop();
    postgres.stop();
  }
}
