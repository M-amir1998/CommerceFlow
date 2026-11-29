import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One-command demo against the running Compose stack (profile {@code demo}). Run it through
 * {@code scripts/demo.sh} or {@code scripts/demo.ps1}, or directly: {@code java
 * scripts/demo/Demo.java}.
 *
 * <ol>
 *   <li>Reads the two client-credential secrets from {@code .env}. They are never printed.
 *   <li>Gets an operator token and a customer token from Keycloak (client credentials).
 *   <li>Creates a demo product (or reuses it) and receives stock through the admin APIs.
 *   <li>Places an order through the gateway with an Idempotency-Key and polls until it is
 *       terminal.
 *   <li>Shows the order, the stock, the payment ledger and the notifications.
 * </ol>
 *
 * <p>Tokens are only held in memory. Only synthetic data is used. Payments are simulated.
 */
public class Demo {

  private static final HttpClient HTTP =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
  private static final Set<String> TERMINAL = Set.of("CONFIRMED", "FAILED", "NEEDS_REVIEW");
  /** Default: a normal checkout. {@code compensation}: the simulated capture is rejected. */
  private static String sku = "DEMO-MUG";

  private static long priceMinor = 1299;

  public static void main(String[] args) throws Exception {
    if (args.length > 0 && args[0].equals("compensation")) {
      // Amounts ending in 402: authorize succeeds, capture is rejected, the saga compensates.
      sku = "DEMO-CAPFAIL";
      priceMinor = 1402;
    } else if (args.length > 0 && args[0].equals("showcase")) {
      showcase();
      return;
    } else if (args.length > 0) {
      throw new IllegalArgumentException("usage: Demo [compensation|showcase]");
    }
    Map<String, String> env = dotenv(Path.of(".env"));
    String keycloak = "http://127.0.0.1:" + env.getOrDefault("KEYCLOAK_HOST_PORT", "8180");
    String gateway = "http://127.0.0.1:" + env.getOrDefault("GATEWAY_HOST_PORT", "8080");
    String product = "http://127.0.0.1:" + env.getOrDefault("PRODUCT_HOST_PORT", "8081");
    String inventory = "http://127.0.0.1:" + env.getOrDefault("INVENTORY_HOST_PORT", "8083");
    String payment = "http://127.0.0.1:" + env.getOrDefault("PAYMENT_HOST_PORT", "8084");
    String notification = "http://127.0.0.1:" + env.getOrDefault("NOTIFICATION_HOST_PORT", "8085");

    step("Tokens from Keycloak (client credentials; values are not shown)");
    String operator = token(keycloak, "commerceflow-ci-admin", secret(env, "KC_CI_ADMIN_SECRET"));
    String customer =
        token(keycloak, "commerceflow-ci-customer", secret(env, "KC_CI_CUSTOMER_SECRET"));
    System.out.println("  operator and customer tokens acquired");

    step("Fixtures: product " + sku + " and 5 units of stock");
    HttpResponse<String> created =
        send(
            "POST",
            product + "/api/v1/admin/products",
            "{\"sku\":\"" + sku + "\",\"name\":\"Demo " + sku + "\","
                + "\"price\":{\"amountMinor\":" + priceMinor + ",\"currency\":\"EUR\"}}",
            operator,
            null);
    System.out.println(
        "  product: "
            + (created.statusCode() == 201
                ? "created"
                : created.statusCode() == 409 ? "already exists" : fail(created)));
    expect(
        send(
            "POST",
            inventory + "/api/v1/admin/inventory/" + sku + "/receipts",
            "{\"quantity\":5,\"reason\":\"demo fixture\"}",
            operator,
            null),
        200);
    System.out.println("  stock received");

    step("Browse the catalog through the gateway (public)");
    HttpResponse<String> catalog = send("GET", gateway + "/api/v1/products?size=5", null, null, null);
    expect(catalog, 200);
    System.out.println(
        "  200, request id " + catalog.headers().firstValue("X-Request-Id").orElse("-"));

    step("Place an order through the gateway");
    String key = "demo-" + UUID.randomUUID();
    HttpResponse<String> placed =
        send(
            "POST",
            gateway + "/api/v1/orders",
            "{\"items\":[{\"sku\":\"" + sku + "\",\"quantity\":1}]}",
            customer,
            key);
    expect(placed, 202);
    String orderId = field(placed.body(), "id");
    System.out.println("  202 Accepted, order " + orderId + ", Idempotency-Key " + key);
    System.out.println(
        "  rate limit: "
            + placed.headers().firstValue("X-RateLimit-Remaining").orElse("-")
            + " order writes left in the current burst");

    step("Poll the order until it is terminal");
    String state = "";
    Instant deadline = Instant.now().plusSeconds(60);
    while (Instant.now().isBefore(deadline)) {
      HttpResponse<String> order =
          send("GET", gateway + "/api/v1/orders/" + orderId, null, customer, null);
      expect(order, 200);
      String now = field(order.body(), "state");
      if (!now.equals(state)) {
        System.out.println("  " + now);
        state = now;
      }
      if (TERMINAL.contains(state)) {
        break;
      }
      Thread.sleep(300);
    }
    if (!TERMINAL.contains(state)) {
      throw new IllegalStateException("order not terminal after 60 s (last state " + state + ")");
    }

    step("Resulting state");
    HttpResponse<String> stock =
        send("GET", inventory + "/api/v1/admin/inventory/" + sku, null, operator, null);
    expect(stock, 200);
    System.out.println(
        "  stock: onHand "
            + field(stock.body(), "onHand")
            + ", reserved "
            + field(stock.body(), "reserved"));
    HttpResponse<String> ledger =
        send("GET", payment + "/api/v1/admin/payments/" + orderId, null, operator, null);
    expect(ledger, 200);
    System.out.println("  payment ledger: " + all(ledger.body(), "entryType"));
    List<String> notes = List.of();
    for (int i = 0; i < 40; i++) {
      HttpResponse<String> n =
          send(
              "GET",
              notification + "/api/v1/admin/notifications?orderId=" + orderId,
              null,
              operator,
              null);
      expect(n, 200);
      notes = pairs(n.body(), "kind", "status");
      if (!notes.isEmpty() && notes.stream().allMatch(s -> s.endsWith(":SENT"))) {
        break;
      }
      Thread.sleep(250);
    }
    System.out.println("  notifications: " + notes + " (local fake sink, nothing is sent)");
    System.out.println("\nDemo finished: order " + orderId + " is " + state + ".");
  }

  // ---- showcase: compact, timestamped output that docs/assets/render_demo_gif.py animates ------

  private static final long T0 = System.nanoTime();

  private static void say(String line) {
    System.out.printf(java.util.Locale.ROOT, "[%6.2fs] %s%n", (System.nanoTime() - T0) / 1e9, line);
  }

  /**
   * Three real scenarios against the running stack, printed as a transcript: a race of 20 buyers
   * for 5 units (sent to the order service directly, because the gateway would rate-limit one
   * customer to a burst of 10), a duplicate POST, and a compensated checkout through the gateway.
   */
  private static void showcase() throws Exception {
    Map<String, String> env = dotenv(Path.of(".env"));
    String keycloak = "http://127.0.0.1:" + env.getOrDefault("KEYCLOAK_HOST_PORT", "8180");
    String gateway = "http://127.0.0.1:" + env.getOrDefault("GATEWAY_HOST_PORT", "8080");
    String product = "http://127.0.0.1:" + env.getOrDefault("PRODUCT_HOST_PORT", "8081");
    String orders = "http://127.0.0.1:" + env.getOrDefault("ORDER_HOST_PORT", "8082");
    String inventory = "http://127.0.0.1:" + env.getOrDefault("INVENTORY_HOST_PORT", "8083");
    String payment = "http://127.0.0.1:" + env.getOrDefault("PAYMENT_HOST_PORT", "8084");
    String operator = token(keycloak, "commerceflow-ci-admin", secret(env, "KC_CI_ADMIN_SECRET"));
    String customer =
        token(keycloak, "commerceflow-ci-customer", secret(env, "KC_CI_CUSTOMER_SECRET"));
    String run = Long.toString(System.currentTimeMillis() % 100000);

    // 1. Race: 20 buyers, 5 units.
    String race = "SHOW-RACE-" + run;
    fixture(product, inventory, operator, race, 1299, 5);
    say("race: 20 buyers, " + race + " has 5 in stock");
    List<String> ids = java.util.Collections.synchronizedList(new ArrayList<>());
    List<HttpResponse<String>> rejected = java.util.Collections.synchronizedList(new ArrayList<>());
    java.util.concurrent.atomic.AtomicInteger shed = new java.util.concurrent.atomic.AtomicInteger();
    try (var pool = java.util.concurrent.Executors.newFixedThreadPool(20)) {
      for (int i = 0; i < 20; i++) {
        pool.submit(
            () -> {
              // A 503 (bulkhead full or breaker open) creates no order: retry with the SAME key
              // after Retry-After, as the API contract tells clients to.
              String buyerKey = "show-" + UUID.randomUUID();
              for (int attempt = 1; attempt <= 20; attempt++) {
                HttpResponse<String> r =
                    send(
                        "POST",
                        orders + "/api/v1/orders",
                        "{\"items\":[{\"sku\":\"" + race + "\",\"quantity\":1}]}",
                        customer,
                        buyerKey);
                if (r.statusCode() == 202) {
                  ids.add(field(r.body(), "id"));
                  return null;
                }
                if (r.statusCode() != 503) {
                  rejected.add(r);
                  return null;
                }
                shed.incrementAndGet();
                // Retry-After (seconds) when the service sends it, plus jitter so the retries
                // do not arrive together again.
                long waitMillis =
                    r.headers()
                        .firstValue("Retry-After")
                        .map(v -> Long.parseLong(v.trim()) * 1000)
                        .orElse(Math.min(2000, 200L * attempt));
                Thread.sleep(
                    waitMillis + java.util.concurrent.ThreadLocalRandom.current().nextLong(300));
              }
              return null;
            });
      }
    }
    if (ids.isEmpty()) {
      if (rejected.isEmpty()) {
        throw new IllegalStateException("race: no order request completed (timeouts or errors)");
      }
      fail(rejected.get(0));
    }
    say("race: " + ids.size() + " of 20 accepted (202), outcome pending; "
        + shed.get() + " overload 503s retried with the same key");
    String lastStock = "";
    Instant deadline = Instant.now().plusSeconds(120);
    while (Instant.now().isBefore(deadline)) {
      HttpResponse<String> st =
          send("GET", inventory + "/api/v1/admin/inventory/" + race, null, operator, null);
      String now = "on hand " + field(st.body(), "onHand") + ", reserved " + field(st.body(), "reserved");
      if (!now.equals(lastStock)) {
        say("stock: " + now);
        lastStock = now;
      }
      int confirmed = 0;
      int failed = 0;
      for (String id : ids) {
        String state =
            field(send("GET", orders + "/api/v1/orders/" + id, null, customer, null).body(), "state");
        confirmed += state.equals("CONFIRMED") ? 1 : 0;
        failed += state.equals("FAILED") ? 1 : 0;
      }
      if (confirmed + failed == ids.size()) {
        say("race: CONFIRMED " + confirmed + ", FAILED " + failed + " (insufficient stock): "
            + (confirmed <= 5 ? "never oversold" : "OVERSOLD"));
        break;
      }
      Thread.sleep(400);
    }

    // 2. Duplicate POST with the same Idempotency-Key.
    String dup = "SHOW-DUP-" + run;
    fixture(product, inventory, operator, dup, 1299, 5);
    String key = "show-dup-" + UUID.randomUUID();
    String body = "{\"items\":[{\"sku\":\"" + dup + "\",\"quantity\":1}]}";
    String first = field(send("POST", gateway + "/api/v1/orders", body, customer, key).body(), "id");
    String second = field(send("POST", gateway + "/api/v1/orders", body, customer, key).body(), "id");
    say("retry with the same Idempotency-Key: " + (first.equals(second) ? "same order " + first.substring(0, 8) + ", no duplicate" : "DIFFERENT ORDERS"));

    // 3. Compensation: authorize succeeds, capture is rejected.
    String comp = "SHOW-COMP-" + run;
    fixture(product, inventory, operator, comp, 1402, 5);
    String order =
        field(
            send(
                    "POST",
                    gateway + "/api/v1/orders",
                    "{\"items\":[{\"sku\":\"" + comp + "\",\"quantity\":1}]}",
                    customer,
                    "show-comp-" + UUID.randomUUID())
                .body(),
            "id");
    say("checkout " + order.substring(0, 8) + " through the gateway (provider will reject the capture)");
    String state = "";
    while (!TERMINAL.contains(state)) {
      String now =
          field(send("GET", gateway + "/api/v1/orders/" + order, null, customer, null).body(), "state");
      if (!now.equals(state)) {
        say("saga: " + now);
        state = now;
      }
      Thread.sleep(150);
    }
    HttpResponse<String> st =
        send("GET", inventory + "/api/v1/admin/inventory/" + comp, null, operator, null);
    say("compensated: stock back to " + field(st.body(), "onHand") + ", payment ledger "
        + all(send("GET", payment + "/api/v1/admin/payments/" + order, null, operator, null).body(), "entryType"));
  }

  private static void fixture(
      String product, String inventory, String operator, String sku, long price, int stock)
      throws Exception {
    HttpResponse<String> created =
        send(
            "POST",
            product + "/api/v1/admin/products",
            "{\"sku\":\"" + sku + "\",\"name\":\"" + sku + "\",\"price\":{\"amountMinor\":" + price
                + ",\"currency\":\"EUR\"}}",
            operator,
            null);
    if (created.statusCode() != 201 && created.statusCode() != 409) {
      fail(created);
    }
    expect(
        send(
            "POST",
            inventory + "/api/v1/admin/inventory/" + sku + "/receipts",
            "{\"quantity\":" + stock + ",\"reason\":\"showcase fixture\"}",
            operator,
            null),
        200);
  }

  // ---- helpers ----------------------------------------------------------------------------

  private static void step(String title) {
    System.out.println("\n== " + title);
  }

  private static Map<String, String> dotenv(Path file) throws Exception {
    if (!Files.exists(file)) {
      throw new IllegalStateException("No .env: run scripts/init-env.sh (or .ps1) first");
    }
    Map<String, String> values = new HashMap<>();
    for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
      int eq = line.indexOf('=');
      if (!line.startsWith("#") && eq > 0) {
        values.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
      }
    }
    return values;
  }

  private static String secret(Map<String, String> env, String name) {
    String value = env.get(name);
    if (value == null || value.isBlank() || value.startsWith("change-me")) {
      throw new IllegalStateException(name + " is not set in .env: run scripts/init-env first");
    }
    return value;
  }

  private static String token(String keycloak, String clientId, String clientSecret)
      throws Exception {
    String form =
        "grant_type=client_credentials&client_id="
            + URLEncoder.encode(clientId, StandardCharsets.UTF_8)
            + "&client_secret="
            + URLEncoder.encode(clientSecret, StandardCharsets.UTF_8);
    HttpResponse<String> r =
        HTTP.send(
            HttpRequest.newBuilder(
                    URI.create(keycloak + "/realms/commerceflow/protocol/openid-connect/token"))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    if (r.statusCode() != 200) {
      // The body of an error response carries no secret, but print only the status anyway.
      throw new IllegalStateException(
          "Keycloak refused client " + clientId + " (HTTP " + r.statusCode() + ")");
    }
    return field(r.body(), "access_token");
  }

  private static HttpResponse<String> send(
      String method, String url, String body, String token, String idempotencyKey)
      throws Exception {
    HttpRequest.Builder b =
        HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(15))
            .method(
                method,
                body == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body));
    if (body != null) {
      b.header("Content-Type", "application/json");
    }
    if (token != null) {
      b.header("Authorization", "Bearer " + token);
    }
    if (idempotencyKey != null) {
      b.header("Idempotency-Key", idempotencyKey);
    }
    return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static void expect(HttpResponse<String> r, int status) {
    if (r.statusCode() != status) {
      fail(r);
    }
  }

  private static String fail(HttpResponse<String> r) {
    throw new IllegalStateException(
        r.request().method()
            + " "
            + r.request().uri().getPath()
            + " answered "
            + r.statusCode()
            + ": "
            + r.body());
  }

  /** First value of a JSON field (string or number) in a small, trusted response. */
  private static String field(String json, String name) {
    Matcher m = valuePattern(name).matcher(json);
    if (!m.find()) {
      throw new IllegalStateException("field " + name + " missing in response");
    }
    return m.group(1) != null ? m.group(1) : m.group(2);
  }

  private static List<String> all(String json, String name) {
    List<String> values = new ArrayList<>();
    Matcher m = valuePattern(name).matcher(json);
    while (m.find()) {
      values.add(m.group(1) != null ? m.group(1) : m.group(2));
    }
    return values;
  }

  private static List<String> pairs(String json, String first, String second) {
    List<String> a = all(json, first);
    List<String> b = all(json, second);
    List<String> out = new ArrayList<>();
    for (int i = 0; i < Math.min(a.size(), b.size()); i++) {
      out.add(a.get(i) + ":" + b.get(i));
    }
    return out;
  }

  private static Pattern valuePattern(String name) {
    return Pattern.compile("\"" + Pattern.quote(name) + "\"\\s*:\\s*(?:\"([^\"]*)\"|(-?[0-9.]+))");
  }
}
