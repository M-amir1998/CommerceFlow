package io.github.mamir1998.commerceflow.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Failure drills on the real platform: service processes are killed (no graceful shutdown) and
 * restarted, the broker and the database are frozen, the payment provider is slowed down, and a
 * saga runs out of its step budget. Faults touch only this test's own processes and containers.
 *
 * <p>Every drill states its invariants first and checks them after recovery, through the public and
 * admin APIs and through independent, read-only database queries (test-only; the services never
 * read each other's databases). <b>Safety</b> (never two charges, never oversold, stock conserved)
 * is checked separately from <b>liveness</b> (the order reaches the expected terminal state once
 * the dependency is back). Recovery times are written to {@code target/drills/drill-results.md}.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class FailureDrillsIT {

  private static final Set<String> TERMINAL = Set.of("CONFIRMED", "FAILED", "MANUAL_REVIEW");
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final HttpClient HTTP =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
  private static final List<String> RESULTS = new ArrayList<>();
  private static Platform platform;

  @BeforeAll
  static void start() throws Exception {
    // Saga deadlines short enough to observe re-sends during an outage, budgets long enough
    // (about a minute) that a restarted service is back before the saga gives up.
    platform =
        new Platform(
            Map.of(
                "order",
                Map.of(
                    "COMMERCEFLOW_SAGA_STEP_TIMEOUT", "PT5S",
                    "COMMERCEFLOW_SAGA_MAX_STEP_TIMEOUT", "PT10S",
                    "COMMERCEFLOW_SAGA_DEADLINE_INTERVAL", "PT1S")));
    for (String sku :
        List.of(
            "DRILL-PAY",
            "DRILL-INV",
            "DRILL-ORD",
            "DRILL-KAFKA",
            "DRILL-DB",
            "DRILL-SLOW",
            "DRILL-DEADLINE")) {
      product(sku, 1299, 20);
    }
  }

  @AfterAll
  static void stop() throws Exception {
    if (platform != null) {
      platform.close();
    }
    Path out = Path.of("target", "drills", "drill-results.md");
    Files.createDirectories(out.getParent());
    String table =
        "| Drill | Fault | Result |\n|---|---|---|\n" + String.join("\n", RESULTS) + "\n";
    Files.writeString(out, table, StandardCharsets.UTF_8);
    System.out.println("DRILL RESULTS\n" + table);
  }

  // ---- drills -------------------------------------------------------------------------------

  @Test
  @Order(1)
  void paymentServiceCrashesAndComesBack() throws Exception {
    platform.kill("payment");
    String order = place("ivy", "DRILL-PAY", "drill-pay-" + UUID.randomUUID());
    awaitState("ivy", order, "AUTHORIZING");
    holdsState("ivy", order, "AUTHORIZING", Duration.ofSeconds(5));

    Duration startup = platform.restart("payment", Map.of());
    Instant ready = Instant.now();
    assertThat(awaitTerminal("ivy", order)).isEqualTo("CONFIRMED");
    Duration recovery = Duration.between(ready, Instant.now());

    // Safety: one approved authorization and one approved capture at the provider, two ledger rows.
    assertThat(providerApproved(order, "AUTHORIZE")).isEqualTo(1);
    assertThat(providerApproved(order, "CAPTURE")).isEqualTo(1);
    assertThat(ledger(order)).containsExactly("AUTHORIZED", "CAPTURED");
    assertStock("DRILL-PAY", 19, 0);
    record(
        "Payment service killed during checkout",
        "kill -9, order waits in AUTHORIZING, restart",
        "CONFIRMED %s after the service was ready (restart took %s); provider charged once"
            .formatted(secs(recovery), secs(startup)));
  }

  @Test
  @Order(2)
  void inventoryServiceCrashesAndComesBack() throws Exception {
    platform.kill("inventory");
    String order = place("jack", "DRILL-INV", "drill-inv-" + UUID.randomUUID());
    awaitState("jack", order, "RESERVING");
    holdsState("jack", order, "RESERVING", Duration.ofSeconds(5));

    Duration startup = platform.restart("inventory", Map.of());
    Instant ready = Instant.now();
    assertThat(awaitTerminal("jack", order)).isEqualTo("CONFIRMED");
    Duration recovery = Duration.between(ready, Instant.now());

    // Re-sent ReserveInventory commands (deadline re-sends while it was down) reserved once.
    assertStock("DRILL-INV", 19, 0);
    assertThat(providerApproved(order, "CAPTURE")).isEqualTo(1);
    record(
        "Inventory service killed during checkout",
        "kill -9, order waits in RESERVING (commands re-sent), restart",
        "CONFIRMED %s after ready (restart %s); stock 20 to 19, reserved 0, one capture"
            .formatted(secs(recovery), secs(startup)));
  }

  @Test
  @Order(3)
  void orderServiceCrashesRightAfterAcceptingAnOrder() throws Exception {
    String key = "drill-ord-" + UUID.randomUUID();
    String order = place("kim", "DRILL-ORD", key);
    platform.kill("order"); // the saga state and the outbox are durable; nothing else is

    Duration startup = platform.restart("order", Map.of());
    Instant ready = Instant.now();
    assertThat(awaitTerminal("kim", order)).isEqualTo("CONFIRMED");
    Duration recovery = Duration.between(ready, Instant.now());

    // The client's retry after the crash gets the same order, not a second one.
    assertThat(place("kim", "DRILL-ORD", key)).isEqualTo(order);
    assertThat(providerApproved(order, "CAPTURE")).isEqualTo(1);
    assertStock("DRILL-ORD", 19, 0);
    record(
        "Order service killed right after a 202",
        "kill -9 within milliseconds of accepting, restart",
        "CONFIRMED %s after ready (restart %s); retried POST returned the same order"
            .formatted(secs(recovery), secs(startup)));
  }

  @Test
  @Order(4)
  void brokerFrozenThenBack() throws Exception {
    Platform.pause(platform.kafka);
    List<String> orders = new ArrayList<>();
    Instant frozen = Instant.now();
    try {
      for (int i = 0; i < 3; i++) {
        // Accepting an order needs PostgreSQL and the catalog only; the outbox holds the event.
        orders.add(place("liam", "DRILL-KAFKA", "drill-kafka-" + UUID.randomUUID()));
      }
      Thread.sleep(10_000);
      for (String o : orders) {
        assertThat(state("liam", o)).as("no progress without the broker").isNotIn(TERMINAL);
      }
    } finally {
      Platform.unpause(platform.kafka);
    }
    Duration outage = Duration.between(frozen, Instant.now());
    Instant back = Instant.now();
    for (String o : orders) {
      assertThat(awaitTerminal("liam", o, Duration.ofSeconds(180))).isEqualTo("CONFIRMED");
    }
    Duration drain = Duration.between(back, Instant.now());
    awaitOutboxEmpty("orders");
    for (String o : orders) {
      assertThat(providerApproved(o, "CAPTURE")).isEqualTo(1);
    }
    assertStock("DRILL-KAFKA", 17, 0);
    record(
        "Kafka frozen",
        "docker pause on the broker for %s, 3 orders placed meanwhile".formatted(secs(outage)),
        "3 orders accepted (202) during the outage, none progressed; all CONFIRMED %s after unpause; outbox empty"
            .formatted(secs(drain)));
  }

  @Test
  @Order(5)
  void databaseFrozenThenBack() throws Exception {
    long ordersBefore = count("orders", "SELECT count(*) FROM customer_order");
    Platform.pause(platform.postgres);
    HttpResponse<String> during;
    Instant sent = Instant.now();
    try {
      during = raw("POST", "/api/v1/orders", "mia", "DRILL-DB", "drill-db-" + UUID.randomUUID());
    } finally {
      Platform.unpause(platform.postgres);
    }
    Duration answeredIn = Duration.between(sent, Instant.now());
    // Liveness of the error path: a clear failure within the timeout budget, never a fake 202.
    assertThat(during.statusCode()).as(during.body()).isGreaterThanOrEqualTo(500);
    assertThat(answeredIn)
        .as("bounded by the JDBC socket timeout (10 s)")
        .isLessThan(Duration.ofSeconds(20));

    Instant back = Instant.now();
    String order =
        await()
            .atMost(Duration.ofSeconds(60))
            .pollInterval(Duration.ofSeconds(1))
            .ignoreExceptions()
            .until(
                () -> place("mia", "DRILL-DB", "drill-db-" + UUID.randomUUID()), id -> id != null);
    Duration firstSuccess = Duration.between(back, Instant.now());
    assertThat(awaitTerminal("mia", order)).isEqualTo("CONFIRMED");
    assertThat(count("orders", "SELECT count(*) FROM customer_order"))
        .as("only the order placed after recovery exists")
        .isEqualTo(ordersBefore + 1);
    assertStock("DRILL-DB", 19, 0);
    record(
        "PostgreSQL frozen",
        "docker pause on the database server (all services) during an order request",
        "HTTP %d after %s (no order created); first order accepted %s after unpause, then CONFIRMED"
            .formatted(during.statusCode(), secs(answeredIn), secs(firstSuccess)));
  }

  @Test
  @Order(6)
  void slowPaymentProviderStillConfirms() throws Exception {
    platform.restart("payment", Map.of("COMMERCEFLOW_PAYMENTS_SIMULATOR_LATENCY", "PT3S"));
    // Warm-up: the first order after a restart also waits for the consumer-group rebalance,
    // which is measured separately in the crash drills.
    String warm = place("noah", "DRILL-SLOW", "drill-slow-" + UUID.randomUUID());
    assertThat(awaitTerminal("noah", warm)).isEqualTo("CONFIRMED");

    Instant placed = Instant.now();
    String order = place("noah", "DRILL-SLOW", "drill-slow-" + UUID.randomUUID());
    assertThat(awaitTerminal("noah", order)).isEqualTo("CONFIRMED");
    Duration took = Duration.between(placed, Instant.now());
    assertThat(took).as("two provider calls of 3 s each").isGreaterThan(Duration.ofSeconds(6));
    assertThat(providerApproved(order, "CAPTURE")).isEqualTo(1);
    platform.restart("payment", Map.of("COMMERCEFLOW_PAYMENTS_SIMULATOR_LATENCY", "PT0S"));
    record(
        "Slow payment provider",
        "3 s latency per provider call (authorize and capture)",
        "CONFIRMED %s after placing (warm consumers; 6 s of it provider latency); one capture"
            .formatted(secs(took)));
  }

  /**
   * Inventory is down: the RESERVING budget runs out and the saga starts compensating (release).
   * Inventory comes back while the release is still being re-sent, so the compensation can be
   * confirmed and the order ends FAILED with the stock untouched. (If the release cannot be
   * confirmed within the compensation budget, the order goes to MANUAL_REVIEW instead: an earlier
   * run of this drill with a short compensation budget did exactly that.)
   */
  @Test
  @Order(7)
  void aSagaThatRunsOutOfBudgetCompensatesOnceInventoryIsBack() throws Exception {
    platform.restart(
        "order",
        Map.of(
            "COMMERCEFLOW_SAGA_STEP_TIMEOUT", "PT1S",
            "COMMERCEFLOW_SAGA_MAX_STEP_TIMEOUT", "PT2S",
            "COMMERCEFLOW_SAGA_BUDGET_RESERVING", "2",
            "COMMERCEFLOW_SAGA_BUDGET_COMPENSATING", "60"));
    platform.kill("inventory");
    Instant placed = Instant.now();
    String order = place("olga", "DRILL-DEADLINE", "drill-deadline-" + UUID.randomUUID());
    awaitState("olga", order, "COMPENSATING");
    Duration gaveUp = Duration.between(placed, Instant.now());

    platform.restart("inventory", Map.of());
    Instant back = Instant.now();
    assertThat(awaitTerminal("olga", order)).isEqualTo("FAILED");
    Duration compensated = Duration.between(back, Instant.now());
    await()
        .atMost(Duration.ofSeconds(60))
        .pollInterval(Duration.ofSeconds(1))
        .untilAsserted(() -> assertStock("DRILL-DEADLINE", 20, 0));
    assertThat(providerApproved(order, "AUTHORIZE")).as("never charged").isZero();
    record(
        "Saga step budget exhausted",
        "inventory down longer than the RESERVING budget (2 re-sends of 1 s and 2 s)",
        "COMPENSATING %s after the order; FAILED %s after inventory was ready; stock untouched (20, 0 reserved); never charged"
            .formatted(secs(gaveUp), secs(compensated)));
  }

  // ---- helpers ------------------------------------------------------------------------------

  private static void record(String drill, String fault, String result) {
    RESULTS.add("| " + drill + " | " + fault + " | " + result + " |");
  }

  private static String secs(Duration d) {
    return String.format(java.util.Locale.ROOT, "%.1f s", d.toMillis() / 1000.0);
  }

  private static void product(String sku, long priceMinor, int stock) {
    call(
        "POST",
        platform.base("product") + "/api/v1/admin/products",
        "{\"sku\":\""
            + sku
            + "\",\"name\":\""
            + sku
            + "\",\"price\":{\"amountMinor\":"
            + priceMinor
            + ",\"currency\":\"EUR\"}}",
        platform.adminToken(),
        null,
        201);
    call(
        "POST",
        platform.base("inventory") + "/api/v1/admin/inventory/" + sku + "/receipts",
        "{\"quantity\":" + stock + ",\"reason\":\"drill setup\"}",
        platform.adminToken(),
        null,
        200);
  }

  private static String place(String customer, String sku, String key) {
    return call(
            "POST",
            platform.base("order") + "/api/v1/orders",
            "{\"items\":[{\"sku\":\"" + sku + "\",\"quantity\":1}]}",
            platform.token(customer, "customer"),
            key,
            202)
        .get("id")
        .asString();
  }

  private static HttpResponse<String> raw(
      String method, String path, String customer, String sku, String key) throws Exception {
    return HTTP.send(
        HttpRequest.newBuilder(URI.create(platform.base("order") + path))
            .timeout(Duration.ofSeconds(30))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + platform.token(customer, "customer"))
            .header("Idempotency-Key", key)
            .method(
                method,
                HttpRequest.BodyPublishers.ofString(
                    "{\"items\":[{\"sku\":\"" + sku + "\",\"quantity\":1}]}"))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private static String state(String customer, String order) {
    return call(
            "GET",
            platform.base("order") + "/api/v1/orders/" + order,
            null,
            platform.token(customer, "customer"),
            null,
            200)
        .get("state")
        .asString();
  }

  private static void awaitState(String customer, String order, String expected) {
    await()
        .atMost(Duration.ofSeconds(30))
        .pollInterval(Duration.ofMillis(250))
        .until(() -> expected.equals(state(customer, order)));
  }

  /** The order stays in {@code expected} for the whole period: no progress, no false outcome. */
  private static void holdsState(String customer, String order, String expected, Duration period)
      throws InterruptedException {
    Instant end = Instant.now().plus(period);
    while (Instant.now().isBefore(end)) {
      assertThat(state(customer, order)).isEqualTo(expected);
      Thread.sleep(500);
    }
  }

  private static String awaitTerminal(String customer, String order) {
    return awaitTerminal(customer, order, Duration.ofSeconds(120));
  }

  private static String awaitTerminal(String customer, String order, Duration max) {
    String[] s = new String[1];
    await()
        .atMost(max)
        .pollInterval(Duration.ofMillis(500))
        .ignoreExceptions()
        .until(
            () -> {
              s[0] = state(customer, order);
              return TERMINAL.contains(s[0]);
            });
    return s[0];
  }

  private static void assertStock(String sku, int onHand, int reserved) {
    JsonNode s =
        call(
            "GET",
            platform.base("inventory") + "/api/v1/admin/inventory/" + sku,
            null,
            platform.adminToken(),
            null,
            200);
    assertThat(s.get("onHand").asInt()).as("%s on hand", sku).isEqualTo(onHand);
    assertThat(s.get("reserved").asInt()).as("%s reserved", sku).isEqualTo(reserved);
  }

  private static List<String> ledger(String order) {
    List<String> types = new ArrayList<>();
    call(
            "GET",
            platform.base("payment") + "/api/v1/admin/payments/" + order,
            null,
            platform.adminToken(),
            null,
            200)
        .get("ledger")
        .forEach(e -> types.add(e.get("entryType").asString()));
    return types;
  }

  /** Independent check at the simulated provider: how often was this order charged? */
  private static long providerApproved(String order, String kind) throws Exception {
    try (Connection c = db("payments");
        PreparedStatement ps =
            c.prepareStatement(
                "SELECT count(*) FROM sim_provider_operation"
                    + " WHERE order_id = ? AND kind = ? AND outcome = 'APPROVED'")) {
      ps.setObject(1, UUID.fromString(order));
      ps.setString(2, kind);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  private static long count(String database, String sql) throws Exception {
    try (Connection c = db(database);
        PreparedStatement ps = c.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      rs.next();
      return rs.getLong(1);
    }
  }

  private static void awaitOutboxEmpty(String database) {
    await()
        .atMost(Duration.ofSeconds(60))
        .pollInterval(Duration.ofSeconds(1))
        .until(
            () ->
                count(database, "SELECT count(*) FROM outbox_message WHERE status <> 'PUBLISHED'")
                    == 0);
  }

  /** Read-only test access with the admin role (never used by the services themselves). */
  private static Connection db(String database) throws Exception {
    return DriverManager.getConnection(
        Platform.jdbc(platform.postgres, database), "cf_admin", "synthetic-admin");
  }

  private static JsonNode call(
      String method, String url, String body, String token, String key, int expected) {
    try {
      HttpRequest.Builder b =
          HttpRequest.newBuilder(URI.create(url))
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
      if (key != null) {
        b.header("Idempotency-Key", key);
      }
      HttpResponse<String> r = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
      assertThat(r.statusCode()).as("%s %s -> %s", method, url, r.body()).isEqualTo(expected);
      return r.body().isBlank() ? JSON.missingNode() : JSON.readTree(r.body());
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }
}
