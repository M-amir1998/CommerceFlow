package io.github.mamir1998.commerceflow.order.adapter.in.web;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.mamir1998.commerceflow.order.application.OrderService;
import io.github.mamir1998.commerceflow.order.application.Requester;
import io.github.mamir1998.commerceflow.order.domain.IdempotencyKey;
import io.github.mamir1998.commerceflow.order.domain.OrderRequest;
import io.github.mamir1998.commerceflow.order.domain.Sku;
import io.github.mamir1998.commerceflow.order.support.PostgresIntegrationTest;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;

/** The saga admin API is for operations admins only, and its retry is audited. */
@AutoConfigureMockMvc
class SagaAdminApiIT extends PostgresIntegrationTest {

  @Autowired private MockMvc mvc;
  @Autowired private OrderService orders;
  private UUID orderId;

  @BeforeEach
  void setUp() {
    resetDatabase();
    catalog.put("MUG-1", 1299, true);
    orderId =
        orders
            .place(
                new Requester("dave", false),
                new IdempotencyKey("admin-" + UUID.randomUUID()),
                OrderRequest.normalize(List.of(new OrderRequest.Item(Sku.of("MUG-1"), 1))))
            .order()
            .id();
  }

  @Test
  void customersAndAnonymousCallersCannotUseTheSagaAdminApi() throws Exception {
    var customer =
        jwt().jwt(j -> j.subject("dave")).authorities(new SimpleGrantedAuthority("ROLE_customer"));
    mvc.perform(get("/api/v1/admin/orders/" + orderId + "/saga"))
        .andExpect(status().isUnauthorized());
    mvc.perform(get("/api/v1/admin/orders/" + orderId + "/saga").with(customer))
        .andExpect(status().isForbidden());
    mvc.perform(post("/api/v1/admin/orders/" + orderId + "/saga/retry").with(customer))
        .andExpect(status().isForbidden());
  }

  @Test
  void operationsAdminsInspectAndRetry() throws Exception {
    var admin =
        jwt()
            .jwt(j -> j.subject("ops-1"))
            .authorities(new SimpleGrantedAuthority("ROLE_operations-admin"));

    mvc.perform(get("/api/v1/admin/orders/" + orderId + "/saga").with(admin))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.state").value("RESERVING"))
        .andExpect(jsonPath("$.waitingFor[0]").value("RESERVE_INVENTORY"));
    mvc.perform(post("/api/v1/admin/orders/" + orderId + "/saga/retry").with(admin))
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.resent").value(true));
    mvc.perform(get("/api/v1/admin/orders/" + orderId + "/saga").with(admin))
        .andExpect(jsonPath("$.audit[0].actor").value("ops-1"))
        .andExpect(jsonPath("$.audit[0].action").value("RETRY"));
    mvc.perform(get("/api/v1/admin/orders/" + UUID.randomUUID() + "/saga").with(admin))
        .andExpect(status().isNotFound());
  }
}
