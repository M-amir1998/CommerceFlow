package io.github.mamir1998.commerceflow.inventory.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.mamir1998.commerceflow.inventory.support.PostgresIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * Route security of the inventory service: anonymous requests get 401, a valid token with the wrong
 * role gets 403, the right role gets through, and routes that are not declared are denied. Token
 * validation itself (signature, issuer, audience, expiry) is exercised with real signed tokens in
 * the end-to-end and Keycloak suites.
 */
@AutoConfigureMockMvc
class InventorySecurityIT extends PostgresIntegrationTest {

  @Autowired private MockMvc mvc;

  private static JwtRequestPostProcessor as(String... roles) {
    SimpleGrantedAuthority[] authorities = new SimpleGrantedAuthority[roles.length];
    for (int i = 0; i < roles.length; i++) {
      authorities[i] = new SimpleGrantedAuthority("ROLE_" + roles[i]);
    }
    return jwt().jwt(j -> j.subject("tester")).authorities(authorities);
  }

  private int statusOf(MockHttpServletRequestBuilder request) throws Exception {
    return mvc.perform(request).andReturn().getResponse().getStatus();
  }

  @Test
  void healthIsAnonymousButOtherActuatorEndpointsAreNot() throws Exception {
    mvc.perform(get("/actuator/health/liveness")).andExpect(status().isOk());
    mvc.perform(get("/actuator/env")).andExpect(status().isUnauthorized());
    assertThat(statusOf(get("/actuator/env").with(as("operations-admin")))).isIn(403, 404);
  }

  @Test
  void undeclaredRoutesAreDeniedEvenWithAToken() throws Exception {
    mvc.perform(get("/api/v1/not-a-route")).andExpect(status().isUnauthorized());
    mvc.perform(
            get("/api/v1/not-a-route")
                .with(
                    as(
                        "customer",
                        "catalog-admin",
                        "inventory-admin",
                        "operations-admin",
                        "internal-service")))
        .andExpect(status().isForbidden());
  }

  @Test
  void stockAdministrationRequiresInventoryAdmin() throws Exception {
    mvc.perform(get("/api/v1/admin/inventory/DESK-1")).andExpect(status().isUnauthorized());
    mvc.perform(get("/api/v1/admin/inventory/DESK-1").with(as("customer", "catalog-admin")))
        .andExpect(status().isForbidden());
    assertThat(statusOf(get("/api/v1/admin/inventory/DESK-1").with(as("inventory-admin"))))
        .isNotIn(401, 403);
  }

  @Test
  void internalReservationApiRequiresTheServiceIdentity() throws Exception {
    mvc.perform(get("/internal/v1/reservations/00000000-0000-0000-0000-000000000001"))
        .andExpect(status().isUnauthorized());
    mvc.perform(
            get("/internal/v1/reservations/00000000-0000-0000-0000-000000000001")
                .with(as("inventory-admin", "operations-admin")))
        .andExpect(status().isForbidden());
    assertThat(
            statusOf(
                get("/internal/v1/reservations/00000000-0000-0000-0000-000000000001")
                    .with(as("internal-service"))))
        .isNotIn(401, 403);
  }
}
