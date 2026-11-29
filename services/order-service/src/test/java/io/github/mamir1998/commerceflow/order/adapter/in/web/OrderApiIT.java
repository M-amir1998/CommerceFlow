package io.github.mamir1998.commerceflow.order.adapter.in.web;

import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import io.github.mamir1998.commerceflow.order.support.PostgresIntegrationTest;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor;
import org.springframework.test.web.servlet.MockMvc;

/**
 * HTTP contract of the order API: status codes, idempotency headers, authentication, roles and
 * object-level authorization (a customer can never see another customer's order).
 */
@AutoConfigureMockMvc
class OrderApiIT extends PostgresIntegrationTest {

  private static final String BODY = "{\"items\": [{\"sku\": \"mug-1\", \"quantity\": 2}]}";

  @Autowired private MockMvc mvc;

  @BeforeEach
  void setUp() {
    resetDatabase();
    catalog.put("MUG-1", 1299, true);
  }

  private static JwtRequestPostProcessor customer(String subject) {
    return jwt()
        .jwt(j -> j.subject(subject))
        .authorities(new SimpleGrantedAuthority("ROLE_customer"));
  }

  private static JwtRequestPostProcessor operationsAdmin() {
    return jwt()
        .jwt(j -> j.subject("ops-1"))
        .authorities(new SimpleGrantedAuthority("ROLE_operations-admin"));
  }

  private String place(String subject, String key) throws Exception {
    String location =
        mvc.perform(
                post("/api/v1/orders")
                    .with(customer(subject))
                    .header("Idempotency-Key", key)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(BODY))
            .andExpect(status().isAccepted())
            .andReturn()
            .getResponse()
            .getHeader("Location");
    return location.substring(location.lastIndexOf('/') + 1);
  }

  @Test
  void placeReturns202WithLocationAndReplayHeader() throws Exception {
    mvc.perform(
            post("/api/v1/orders")
                .with(customer("alice"))
                .header("Idempotency-Key", "order-key-001")
                .contentType(MediaType.APPLICATION_JSON)
                .content(BODY))
        .andExpect(status().isAccepted())
        .andExpect(header().exists("Location"))
        .andExpect(header().string("Idempotent-Replayed", "false"))
        .andExpect(jsonPath("$.state").value("RESERVING"))
        .andExpect(jsonPath("$.total.amountMinor").value(2598))
        .andExpect(jsonPath("$.lines[0].unitPrice.amountMinor").value(1299))
        .andExpect(jsonPath("$.customerId").doesNotExist());

    mvc.perform(
            post("/api/v1/orders")
                .with(customer("alice"))
                .header("Idempotency-Key", "order-key-001")
                .contentType(MediaType.APPLICATION_JSON)
                .content(BODY))
        .andExpect(status().isAccepted())
        .andExpect(header().string("Idempotent-Replayed", "true"));

    mvc.perform(
            post("/api/v1/orders")
                .with(customer("alice"))
                .header("Idempotency-Key", "order-key-001")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"items\": [{\"sku\": \"mug-1\", \"quantity\": 3}]}"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));
  }

  @Test
  void clientsCannotSendPricesTotalsOrCustomerIds() throws Exception {
    mvc.perform(
            post("/api/v1/orders")
                .with(customer("alice"))
                .header("Idempotency-Key", "order-key-002")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"items\": [{\"sku\": \"MUG-1\", \"quantity\": 1}], \"totalMinor\": 1,"
                        + " \"customerId\": \"bob\"}"))
        .andExpect(status().isBadRequest());
    mvc.perform(
            post("/api/v1/orders")
                .with(customer("alice"))
                .header("Idempotency-Key", "order-key-003")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"items\": [{\"sku\": \"MUG-1\", \"quantity\": 1, \"unitPriceMinor\": 1}]}"))
        .andExpect(status().isBadRequest());
  }

  @Test
  void requestValidation() throws Exception {
    mvc.perform(
            post("/api/v1/orders")
                .with(customer("alice"))
                .contentType(MediaType.APPLICATION_JSON)
                .content(BODY))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REQUIRED"));
    mvc.perform(
            post("/api/v1/orders")
                .with(customer("alice"))
                .header("Idempotency-Key", "x")
                .contentType(MediaType.APPLICATION_JSON)
                .content(BODY))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    mvc.perform(
            post("/api/v1/orders")
                .with(customer("alice"))
                .header("Idempotency-Key", "order-key-004")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"items\": [{\"sku\": \"MUG-1\", \"quantity\": 101}]}"))
        .andExpect(status().isBadRequest());
    mvc.perform(
            post("/api/v1/orders")
                .with(customer("alice"))
                .header("Idempotency-Key", "order-key-005")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"items\": [{\"sku\": \"GONE-1\", \"quantity\": 1}]}"))
        .andExpect(status().isUnprocessableContent())
        .andExpect(jsonPath("$.code").value("PRODUCTS_UNAVAILABLE"))
        .andExpect(jsonPath("$.skus[0]").value("GONE-1"));
  }

  @Test
  void catalogOutageIs503() throws Exception {
    catalog.setDown(true);
    mvc.perform(
            post("/api/v1/orders")
                .with(customer("alice"))
                .header("Idempotency-Key", "order-key-006")
                .contentType(MediaType.APPLICATION_JSON)
                .content(BODY))
        .andExpect(status().isServiceUnavailable())
        .andExpect(jsonPath("$.code").value("CATALOG_UNAVAILABLE"))
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                .string("Retry-After", "1"));
  }

  @Test
  void authenticationAndRolesAreEnforced() throws Exception {
    mvc.perform(post("/api/v1/orders").contentType(MediaType.APPLICATION_JSON).content(BODY))
        .andExpect(status().isUnauthorized());
    mvc.perform(get("/api/v1/orders")).andExpect(status().isUnauthorized());
    // A valid token without the customer role cannot place orders.
    mvc.perform(
            post("/api/v1/orders")
                .with(jwt().jwt(j -> j.subject("mallory")))
                .header("Idempotency-Key", "order-key-007")
                .contentType(MediaType.APPLICATION_JSON)
                .content(BODY))
        .andExpect(status().isForbidden());
    // Operations admins read orders but do not place them.
    mvc.perform(
            post("/api/v1/orders")
                .with(operationsAdmin())
                .header("Idempotency-Key", "order-key-008")
                .contentType(MediaType.APPLICATION_JSON)
                .content(BODY))
        .andExpect(status().isForbidden());
    mvc.perform(get("/actuator/health")).andExpect(status().isOk());
    mvc.perform(get("/actuator/env").with(operationsAdmin())).andExpect(status().isForbidden());
  }

  /** Broken object-level authorization check: B must not learn anything about A's order. */
  @Test
  void customersCannotSeeEachOthersOrdersButOperationsAdminsCan() throws Exception {
    String aliceOrder = place("alice", "order-key-009");

    mvc.perform(get("/api/v1/orders/" + aliceOrder).with(customer("alice")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.id").value(aliceOrder));
    mvc.perform(get("/api/v1/orders/" + aliceOrder).with(customer("bob")))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("ORDER_NOT_FOUND"));
    mvc.perform(get("/api/v1/orders/" + UUID.randomUUID()).with(customer("bob")))
        .andExpect(status().isNotFound());
    mvc.perform(get("/api/v1/orders/" + aliceOrder).with(operationsAdmin()))
        .andExpect(status().isOk());
    mvc.perform(get("/api/v1/orders").with(customer("bob")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items", hasSize(0)));
  }

  @Test
  void historyIsKeysetPaginatedNewestFirstWithoutOverlap() throws Exception {
    for (int i = 0; i < 5; i++) {
      place("carol", "history-key-" + i);
    }
    String first =
        mvc.perform(get("/api/v1/orders").param("limit", "2").with(customer("carol")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.items", hasSize(2)))
            .andReturn()
            .getResponse()
            .getContentAsString();
    String cursor1 = JsonPath.read(first, "$.nextCursor");
    String second =
        mvc.perform(
                get("/api/v1/orders")
                    .param("limit", "2")
                    .param("cursor", cursor1)
                    .with(customer("carol")))
            .andExpect(jsonPath("$.items", hasSize(2)))
            .andReturn()
            .getResponse()
            .getContentAsString();
    String cursor2 = JsonPath.read(second, "$.nextCursor");
    mvc.perform(
            get("/api/v1/orders")
                .param("limit", "2")
                .param("cursor", cursor2)
                .with(customer("carol")))
        .andExpect(jsonPath("$.items", hasSize(1)))
        .andExpect(jsonPath("$.nextCursor").value(nullValue()));

    String firstId = JsonPath.read(first, "$.items[0].id");
    String thirdId = JsonPath.read(second, "$.items[0].id");
    org.assertj.core.api.Assertions.assertThat(firstId).isNotEqualTo(thirdId);

    mvc.perform(get("/api/v1/orders").param("cursor", "garbage").with(customer("carol")))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("INVALID_QUERY"));
    mvc.perform(get("/api/v1/orders").param("limit", "500").with(customer("carol")))
        .andExpect(status().isBadRequest());
  }
}
