package io.github.mamir1998.commerceflow.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.nimbusds.jose.jwk.RSAKey;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Checkout across the real services, running as separate processes on a real broker and real
 * PostgreSQL. Each scenario uses its own SKU, so scenarios do not influence each other. Prices
 * carry the simulated provider's scenario markers (amount % 1000): 401 decline, 402 capture
 * rejected, 505 unconfirmable.
 */
class CheckoutEndToEndIT {

  private static final Set<String> TERMINAL = Set.of("CONFIRMED", "FAILED", "MANUAL_REVIEW");
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final HttpClient HTTP =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
  private static Platform platform;

  @BeforeAll
  static void start() throws Exception {
    platform = new Platform();
    // One SKU per mutating scenario, so assertions on absolute stock never depend on test order.
    product("E2E-OK", 1299, 10);
    product("E2E-DUP", 1299, 10);
    product("E2E-GW", 1299, 10);
    product("E2E-SCARCE", 1299, 5);
    product("E2E-DECLINE", 1401, 5);
    product("E2E-CAPFAIL", 1402, 5);
    product("E2E-UNKNOWN", 1505, 5);
  }

  @AfterAll
  static void stop() {
    if (platform != null) {
      platform.close();
    }
  }

  // ---- HTTP helpers ---------------------------------------------------------------------------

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
        "{\"quantity\":" + stock + ",\"reason\":\"e2e setup\"}",
        platform.adminToken(),
        null,
        200);
  }

  private static String place(String customer, String sku, int quantity, String key) {
    JsonNode order =
        call(
            "POST",
            platform.base("order") + "/api/v1/orders",
            "{\"items\":[{\"sku\":\"" + sku + "\",\"quantity\":" + quantity + "}]}",
            platform.token(customer, "customer"),
            key,
            202);
    return order.get("id").asString();
  }

  private static String awaitTerminal(String customer, String orderId) {
    String token = platform.token(customer, "customer");
    String[] state = new String[1];
    await()
        .atMost(Duration.ofSeconds(60))
        .pollInterval(Duration.ofMillis(250))
        .until(
            () -> {
              state[0] =
                  call(
                          "GET",
                          platform.base("order") + "/api/v1/orders/" + orderId,
                          null,
                          token,
                          null,
                          200)
                      .get("state")
                      .asString();
              return TERMINAL.contains(state[0]);
            });
    return state[0];
  }

  private static JsonNode stock(String sku) {
    return call(
        "GET",
        platform.base("inventory") + "/api/v1/admin/inventory/" + sku,
        null,
        platform.adminToken(),
        null,
        200);
  }

  private static List<String> ledger(String orderId) {
    List<String> entries = new ArrayList<>();
    call(
            "GET",
            platform.base("payment") + "/api/v1/admin/payments/" + orderId,
            null,
            platform.adminToken(),
            null,
            200)
        .get("ledger")
        .forEach(
            e -> entries.add(e.get("entryType").asString() + ":" + e.get("amountMinor").asLong()));
    return entries;
  }

  /** Notifications recorded and delivered for an order, as "KIND:STATUS", once delivery settled. */
  private static List<String> notificationsOf(String orderId) {
    List<String> entries = new ArrayList<>();
    await()
        .atMost(Duration.ofSeconds(30))
        .pollInterval(Duration.ofMillis(250))
        .until(
            () -> {
              entries.clear();
              call(
                      "GET",
                      platform.base("notification")
                          + "/api/v1/admin/notifications?orderId="
                          + orderId,
                      null,
                      platform.adminToken(),
                      null,
                      200)
                  .forEach(
                      n ->
                          entries.add(n.get("kind").asString() + ":" + n.get("status").asString()));
              return !entries.isEmpty() && entries.stream().allMatch(e -> e.endsWith(":SENT"));
            });
    return entries;
  }

  // ---- scenarios ------------------------------------------------------------------------------

  @Test
  void happyPathConfirmsWithStockDeductedAndExactlyOneCapture() {
    String orderId = place("alice", "E2E-OK", 2, "e2e-happy-" + UUID.randomUUID());

    assertThat(awaitTerminal("alice", orderId)).isEqualTo("CONFIRMED");
    JsonNode s = stock("E2E-OK");
    assertThat(s.get("onHand").asInt()).isEqualTo(8);
    assertThat(s.get("reserved").asInt()).isZero();
    assertThat(ledger(orderId)).containsExactly("AUTHORIZED:2598", "CAPTURED:2598");
    assertThat(notificationsOf(orderId)).containsExactly("ORDER_CONFIRMED:SENT");
  }

  @Test
  void insufficientStockFailsWithoutTouchingStockOrMoney() {
    String orderId = place("bob", "E2E-SCARCE", 6, "e2e-scarce-" + UUID.randomUUID());

    assertThat(awaitTerminal("bob", orderId)).isEqualTo("FAILED");
    assertThat(stock("E2E-SCARCE").get("reserved").asInt()).isZero();
    assertThat(ledger(orderId)).isEmpty();
    assertThat(notificationsOf(orderId)).containsExactly("ORDER_FAILED:SENT");
  }

  @Test
  void declinedPaymentFailsAndReleasesTheStock() {
    String orderId = place("carol", "E2E-DECLINE", 1, "e2e-decline-" + UUID.randomUUID());

    assertThat(awaitTerminal("carol", orderId)).isEqualTo("FAILED");
    await()
        .atMost(Duration.ofSeconds(10))
        .until(() -> stock("E2E-DECLINE").get("reserved").asInt() == 0);
    assertThat(stock("E2E-DECLINE").get("onHand").asInt()).isEqualTo(5);
    assertThat(ledger(orderId)).isEmpty();
  }

  @Test
  void captureRejectedAfterStockCommitReversesStockAndVoidsTheAuthorization() {
    String orderId = place("dave", "E2E-CAPFAIL", 1, "e2e-capfail-" + UUID.randomUUID());

    assertThat(awaitTerminal("dave", orderId)).isEqualTo("FAILED");
    assertThat(stock("E2E-CAPFAIL").get("onHand").asInt()).as("stock reversed").isEqualTo(5);
    assertThat(ledger(orderId)).containsExactly("AUTHORIZED:1402", "VOIDED:1402");
  }

  @Test
  void unconfirmablePaymentGoesToManualReviewWithoutCapture() {
    String orderId = place("erin", "E2E-UNKNOWN", 1, "e2e-unknown-" + UUID.randomUUID());

    assertThat(awaitTerminal("erin", orderId)).isEqualTo("MANUAL_REVIEW");
    assertThat(ledger(orderId)).isEmpty();
    assertThat(notificationsOf(orderId)).containsExactly("ORDER_NEEDS_REVIEW:SENT");
  }

  @Test
  void aRetriedPostCreatesOneOrderAndOthersCannotSeeIt() {
    String key = "e2e-dup-" + UUID.randomUUID();
    String first = place("frank", "E2E-DUP", 1, key);
    String second = place("frank", "E2E-DUP", 1, key);

    assertThat(second).isEqualTo(first);
    call(
        "GET",
        platform.base("order") + "/api/v1/orders/" + first,
        null,
        platform.token("grace", "customer"),
        null,
        404);
    call("GET", platform.base("order") + "/api/v1/orders/" + first, null, null, null, 401);
    assertThat(awaitTerminal("frank", first)).isEqualTo("CONFIRMED");
  }

  /**
   * Real token validation in every service (not a test double): only a token signed by the issuer's
   * key, for this issuer and audience, unexpired, with the right role, gets through.
   */
  @Test
  void everyServiceRejectsForgedExpiredOrMisaddressedTokens() throws Exception {
    RSAKey foreignKey = Platform.newKey();
    RSAKey own = platform.signingKey();
    Object roles =
        Platform.roleClaim("customer", "catalog-admin", "inventory-admin", "operations-admin");
    String wrongAudience =
        platform.token(own, c -> c.audience("another-api").claim("realm_access", roles));
    String wrongIssuer =
        platform.token(
            own, c -> c.issuer("http://127.0.0.1:1/realms/evil").claim("realm_access", roles));
    String expired =
        platform.token(
            own,
            c ->
                c.issueTime(Date.from(Instant.now().minusSeconds(3600)))
                    .expirationTime(Date.from(Instant.now().minusSeconds(1800)))
                    .claim("realm_access", roles));
    String foreign = platform.token(foreignKey, c -> c.claim("realm_access", roles));
    String unsigned = platform.adminToken();
    unsigned =
        java.util.Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(
                    "{\"alg\":\"none\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8))
            + unsigned.substring(unsigned.indexOf('.'), unsigned.lastIndexOf('.') + 1);

    List<String> protectedRoutes =
        List.of(
            platform.base("product") + "/api/v1/admin/products",
            platform.base("inventory") + "/api/v1/admin/inventory/E2E-OK",
            platform.base("order") + "/api/v1/orders",
            platform.base("payment") + "/api/v1/admin/payments/" + UUID.randomUUID(),
            platform.base("notification")
                + "/api/v1/admin/notifications?orderId="
                + UUID.randomUUID());
    for (String url : protectedRoutes) {
      for (String bad : List.of(wrongAudience, wrongIssuer, expired, foreign, unsigned)) {
        call("GET", url, null, bad, null, 401);
      }
      call("GET", url, null, null, null, 401);
    }
    // Valid token, wrong role: authenticated but forbidden.
    String customer = platform.token("mallory", "customer");
    call("GET", protectedRoutes.get(0), null, customer, null, 403);
    call("GET", protectedRoutes.get(1), null, customer, null, 403);
    call("GET", protectedRoutes.get(3), null, customer, null, 403);
    call("GET", protectedRoutes.get(4), null, customer, null, 403);
    // The catalog stays publicly readable.
    call("GET", platform.base("product") + "/api/v1/products", null, null, null, 200);
  }

  /** The public path: browse the catalog, place and read an order through the gateway only. */
  @Test
  void checkoutThroughTheGatewayWithRequestIds() throws Exception {
    String gw = platform.base("gateway");
    HttpResponse<String> catalog =
        HTTP.send(
            HttpRequest.newBuilder(URI.create(gw + "/api/v1/products?size=5"))
                .timeout(Duration.ofSeconds(20))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertThat(catalog.statusCode()).isEqualTo(200);
    assertThat(catalog.headers().firstValue("X-Request-Id")).isPresent();

    String token = platform.token("henry", "customer");
    HttpResponse<String> placed =
        HTTP.send(
            HttpRequest.newBuilder(URI.create(gw + "/api/v1/orders"))
                .timeout(Duration.ofSeconds(20))
                .header("Authorization", "Bearer " + token)
                .header("Idempotency-Key", "e2e-gw-" + UUID.randomUUID())
                .header("Content-Type", "application/json")
                .header("X-Request-Id", "e2e-gateway-check")
                .POST(
                    HttpRequest.BodyPublishers.ofString(
                        "{\"items\":[{\"sku\":\"E2E-GW\",\"quantity\":1}]}"))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertThat(placed.statusCode()).as(placed.body()).isEqualTo(202);
    assertThat(placed.headers().firstValue("X-Request-Id")).hasValue("e2e-gateway-check");
    // The order-write bucket in Redis was consulted (capacity 10, so 9 tokens are left).
    assertThat(placed.headers().firstValue("X-RateLimit-Remaining")).hasValue("9");
    String orderId = JSON.readTree(placed.body()).get("id").asString();

    String[] state = new String[1];
    await()
        .atMost(Duration.ofSeconds(60))
        .pollInterval(Duration.ofMillis(250))
        .until(
            () -> {
              state[0] =
                  call("GET", gw + "/api/v1/orders/" + orderId, null, token, null, 200)
                      .get("state")
                      .asString();
              return TERMINAL.contains(state[0]);
            });
    assertThat(state[0]).isEqualTo("CONFIRMED");

    // Not reachable through the gateway, even with a valid admin token.
    call(
        "GET", gw + "/internal/v1/reservations/" + orderId, null, platform.adminToken(), null, 403);
    call(
        "GET",
        gw + "/api/v1/admin/orders/" + orderId + "/saga",
        null,
        platform.adminToken(),
        null,
        403);
    call("POST", gw + "/api/v1/orders", "{}", null, null, 401);
  }

  /** Twenty buyers race for five units across all services: exactly five orders confirm. */
  @Test
  void limitedStockUnderConcurrentCheckoutsNeverOversells() throws Exception {
    product("E2E-RUSH", 999, 5);
    ExecutorService pool = Executors.newFixedThreadPool(10);
    List<Future<String>> placed = new ArrayList<>();
    try {
      for (int i = 0; i < 20; i++) {
        String customer = "rush-" + i;
        Callable<String> task =
            () -> place(customer, "E2E-RUSH", 1, "e2e-rush-" + UUID.randomUUID());
        placed.add(pool.submit(task));
      }
      int confirmed = 0;
      int failed = 0;
      for (int i = 0; i < placed.size(); i++) {
        String state = awaitTerminal("rush-" + i, placed.get(i).get());
        if (state.equals("CONFIRMED")) {
          confirmed++;
        } else if (state.equals("FAILED")) {
          failed++;
        }
      }
      assertThat(confirmed).isEqualTo(5);
      assertThat(failed).isEqualTo(15);
      JsonNode s = stock("E2E-RUSH");
      assertThat(s.get("onHand").asInt()).isZero();
      assertThat(s.get("reserved").asInt()).isZero();
    } finally {
      pool.shutdownNow();
    }
  }
}
