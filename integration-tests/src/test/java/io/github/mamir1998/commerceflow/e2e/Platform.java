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
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * The whole platform for end-to-end tests: PostgreSQL with every service database (created by the
 * real init script), one Kafka broker with the real topics, Redis, a test-only OIDC issuer, and the
 * five service jars plus the gateway running as separate processes. Everything is synthetic and
 * local; tokens are signed with a key generated for this run only.
 */
final class Platform implements AutoCloseable {

  static final String ISSUER_PATH = "/realms/e2e";

  final PostgreSQLContainer postgres;
  final KafkaContainer kafka;
  final GenericContainer<?> redis;
  private final Map<String, Map<String, String>> overrides;
  final WireMockServer issuer;
  private final RSAKey signingKey;
  private final Map<String, ServiceProcess> services = new LinkedHashMap<>();
  private final Map<String, String> modules = new HashMap<>();
  private final Map<String, Map<String, String>> environments = new HashMap<>();
  private final Map<String, Integer> ports = new HashMap<>();

  Platform() throws Exception {
    this(Map.of());
  }

  /**
   * @param overrides extra environment per service name (for example shorter saga deadlines)
   */
  Platform(Map<String, Map<String, String>> overrides) throws Exception {
    this.overrides = overrides;
    postgres = postgresWithServiceDatabases();
    kafka = new KafkaContainer(DockerImageName.parse("apache/kafka:4.2.2"));
    redis =
        new GenericContainer<>(DockerImageName.parse("redis:8.12.0-alpine")).withExposedPorts(6379);
    postgres.start();
    kafka.start();
    redis.start();
    createTopics();

    signingKey = newKey();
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

    // If any service fails to start or become ready, stop everything already launched: the
    // caller never gets a Platform to close, and child processes outlive the test JVM.
    // (Found when a slow machine missed the readiness window and six service JVMs leaked.)
    try {
      for (String s :
          List.of("product", "inventory", "payment", "order", "notification", "gateway")) {
        ports.put(s, ServiceProcess.freePort());
      }
      start(
          "product",
          "product-service",
          ports,
          Map.of("CATALOG_DB_URL", jdbc("catalog"), "CATALOG_DB_PASSWORD", "synthetic-catalog"));
      start(
          "inventory",
          "inventory-service",
          ports,
          Map.of(
              "INVENTORY_DB_URL",
              jdbc("inventory"),
              "INVENTORY_DB_PASSWORD",
              "synthetic-inventory"));
      start(
          "payment",
          "payment-service",
          ports,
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
          ports,
          Map.of(
              "ORDERS_DB_URL",
              jdbc("orders"),
              "ORDERS_DB_PASSWORD",
              "synthetic-orders",
              "CATALOG_BASE_URL",
              "http://127.0.0.1:" + ports.get("product")));
      start(
          "notification",
          "notification-worker",
          ports,
          Map.of(
              "NOTIFICATIONS_DB_URL",
              jdbc("notifications"),
              "NOTIFICATIONS_DB_PASSWORD",
              "synthetic-notifications"));
      start(
          "gateway",
          "api-gateway",
          ports,
          Map.of(
              "CATALOG_BASE_URL",
              "http://127.0.0.1:" + ports.get("product"),
              "ORDERS_BASE_URL",
              "http://127.0.0.1:" + ports.get("order"),
              "MANAGEMENT_PORT",
              Integer.toString(ServiceProcess.freePort())));
    } catch (Exception | Error e) {
      close();
      throw e;
    }
  }

  /** PostgreSQL with the real init script: one database and non-superuser role per service. */
  static PostgreSQLContainer postgresWithServiceDatabases() {
    return new PostgreSQLContainer(DockerImageName.parse("postgres:18.7-alpine3.24"))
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
                ServiceProcess.REPO.resolve(
                    "deployment/compose/postgres/init/01-create-service-databases.sh")),
            "/docker-entrypoint-initdb.d/01-create-service-databases.sh");
  }

  static String jdbc(PostgreSQLContainer postgres, String database) {
    return "jdbc:postgresql://"
        + postgres.getHost()
        + ":"
        + postgres.getMappedPort(5432)
        + "/"
        + database;
  }

  static RSAKey newKey() throws JOSEException {
    return new RSAKeyGenerator(2048).keyID("e2e-" + System.nanoTime()).generate();
  }

  String base(String service) {
    return services.get(service).base();
  }

  String issuerUri() {
    return "http://127.0.0.1:" + issuer.port() + ISSUER_PATH;
  }

  /** A signed access token as Keycloak would issue it (issuer, audience, realm roles). */
  String token(String subject, String... roles) {
    return token(signingKey, c -> c.subject(subject).claim("realm_access", roleClaim(roles)));
  }

  /** Admin token for setup and inspection calls (catalog, inventory and operations admin). */
  String adminToken() {
    return token("e2e-operator", "catalog-admin", "inventory-admin", "operations-admin");
  }

  /** A valid token, then {@code customize} breaks it (wrong audience, expired, foreign key...). */
  String token(RSAKey key, Consumer<JWTClaimsSet.Builder> customize) {
    try {
      JWTClaimsSet.Builder claims =
          new JWTClaimsSet.Builder()
              .issuer(issuerUri())
              .subject("e2e-user")
              .audience("commerceflow-api")
              .issueTime(new Date())
              .expirationTime(Date.from(Instant.now().plusSeconds(600)));
      customize.accept(claims);
      SignedJWT jwt =
          new SignedJWT(
              new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(),
              claims.build());
      jwt.sign(new RSASSASigner(key));
      return jwt.serialize();
    } catch (JOSEException e) {
      throw new IllegalStateException(e);
    }
  }

  RSAKey signingKey() {
    return signingKey;
  }

  static Map<String, Object> roleClaim(String... roles) {
    return Map.of("roles", List.of(roles));
  }

  private String jdbc(String database) {
    return jdbc(postgres, database);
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

  private void start(
      String name, String module, Map<String, Integer> ports, Map<String, String> env)
      throws Exception {
    Map<String, String> all = new HashMap<>(env);
    all.put("KAFKA_BOOTSTRAP_SERVERS", kafka.getBootstrapServers());
    all.put("OIDC_ISSUER_URI", issuerUri());
    all.putAll(overrides.getOrDefault(name, Map.of()));
    // Product cache and gateway rate limits; the other services ignore it.
    all.put("REDIS_HOST", redis.getHost());
    all.put("REDIS_PORT", Integer.toString(redis.getMappedPort(6379)));
    modules.put(name, module);
    environments.put(name, all);
    services.put(name, ServiceProcess.launch(name, module, ports.get(name), all));
    // One at a time: six JVMs starting together on a memory-starved machine (a laptop with other
    // applications, a small CI agent) page each other out and all miss the readiness window,
    // while each one alone starts in seconds. Sequential start costs little and removes that.
    services.get(name).awaitReady();
  }

  // ---- fault injection (project-owned processes and containers only) -------------------------

  /** Kills the service process without a graceful shutdown, like a crash or OOM kill. */
  void kill(String name) {
    services.get(name).kill();
  }

  /** Starts the service again on the same port with the same environment plus {@code extra}. */
  Duration restart(String name, Map<String, String> extra) throws Exception {
    ServiceProcess old = services.get(name);
    if (old.isAlive()) {
      old.kill();
    }
    Map<String, String> env = new HashMap<>(environments.get(name));
    env.putAll(extra);
    environments.put(name, env);
    long start = System.nanoTime();
    ServiceProcess fresh = ServiceProcess.launch(name, modules.get(name), ports.get(name), env);
    services.put(name, fresh);
    fresh.awaitReady();
    return Duration.ofNanos(System.nanoTime() - start);
  }

  /** Freezes a container (network and process stop answering), like a hung dependency. */
  static void pause(org.testcontainers.containers.GenericContainer<?> c) {
    DockerClientFactory.instance().client().pauseContainerCmd(c.getContainerId()).exec();
  }

  static void unpause(org.testcontainers.containers.GenericContainer<?> c) {
    DockerClientFactory.instance().client().unpauseContainerCmd(c.getContainerId()).exec();
  }

  @Override
  public void close() {
    services.values().forEach(ServiceProcess::close);
    if (issuer != null) {
      issuer.stop();
    }
    redis.stop();
    kafka.stop();
    postgres.stop();
  }
}
