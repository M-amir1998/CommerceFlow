package io.github.mamir1998.commerceflow.inventory.adapter.in.web;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.mamir1998.commerceflow.inventory.support.PostgresIntegrationTest;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;

/** HTTP contract of the inventory service against real PostgreSQL. */
@AutoConfigureMockMvc
@WithMockUser(roles = {"inventory-admin", "internal-service"})
class InventoryApiIT extends PostgresIntegrationTest {

  @Autowired private MockMvc mvc;

  @BeforeEach
  void setUp() throws Exception {
    resetDatabase();
    mvc.perform(
            post("/api/v1/admin/inventory/desk-1/receipts")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"quantity\": 3, \"reason\": \"delivery 42\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.sku").value("DESK-1"))
        .andExpect(jsonPath("$.available").value(3));
  }

  private String reserveBody(UUID orderId, int quantity) {
    return """
        {"orderId": "%s", "lines": [{"sku": "desk-1", "quantity": %d}],
         "expiresAt": "%s"}
        """
        .formatted(orderId, quantity, START.plusSeconds(600));
  }

  @Test
  void reserveReplayAndConflict() throws Exception {
    UUID orderId = UUID.randomUUID();

    mvc.perform(
            post("/internal/v1/reservations")
                .contentType(MediaType.APPLICATION_JSON)
                .content(reserveBody(orderId, 2)))
        .andExpect(status().isCreated())
        .andExpect(header().string("Location", "/internal/v1/reservations/" + orderId))
        .andExpect(jsonPath("$.outcome").value("RESERVED"))
        .andExpect(jsonPath("$.replayed").value(false))
        .andExpect(jsonPath("$.lines[0].sku").value("DESK-1"));

    mvc.perform(
            post("/internal/v1/reservations")
                .contentType(MediaType.APPLICATION_JSON)
                .content(reserveBody(orderId, 2)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.replayed").value(true));

    mvc.perform(
            post("/internal/v1/reservations")
                .contentType(MediaType.APPLICATION_JSON)
                .content(reserveBody(orderId, 1)))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("RESERVATION_CONFLICT"));

    mvc.perform(get("/internal/v1/reservations/" + orderId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.state").value("RESERVED"));
    mvc.perform(get("/api/v1/admin/inventory/DESK-1"))
        .andExpect(jsonPath("$.reserved").value(2))
        .andExpect(jsonPath("$.available").value(1));
  }

  @Test
  void insufficientStockIsAStoredRejection() throws Exception {
    mvc.perform(
            post("/internal/v1/reservations")
                .contentType(MediaType.APPLICATION_JSON)
                .content(reserveBody(UUID.randomUUID(), 4)))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.outcome").value("REJECTED"))
        .andExpect(jsonPath("$.rejectReason").value("INSUFFICIENT_STOCK"));
  }

  @Test
  void validationAndNotFoundAreProblemDetails() throws Exception {
    mvc.perform(
            post("/internal/v1/reservations")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"orderId\": \"%s\", \"lines\": [], \"expiresAt\": \"%s\"}"
                        .formatted(UUID.randomUUID(), START.plusSeconds(60))))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    mvc.perform(
            post("/internal/v1/reservations")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    reserveBody(UUID.randomUUID(), 1).replace("\"lines\"", "\"x\": 1, \"lines\"")))
        .andExpect(status().isBadRequest());
    mvc.perform(get("/internal/v1/reservations/" + UUID.randomUUID()))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("RESERVATION_NOT_FOUND"));
    mvc.perform(get("/api/v1/admin/inventory/NOPE-1"))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("STOCK_ITEM_NOT_FOUND"));
  }

  @Test
  void adjustmentBelowReservedIs409() throws Exception {
    mvc.perform(
            post("/internal/v1/reservations")
                .contentType(MediaType.APPLICATION_JSON)
                .content(reserveBody(UUID.randomUUID(), 3)))
        .andExpect(status().isCreated());
    mvc.perform(
            post("/api/v1/admin/inventory/DESK-1/adjustments")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"delta\": -1, \"reason\": \"broken in warehouse\"}"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("STOCK_ADJUSTMENT_REJECTED"));
  }

  @Test
  void lifecycleEndpoints() throws Exception {
    UUID committed = UUID.randomUUID();
    mvc.perform(
            post("/internal/v1/reservations")
                .contentType(MediaType.APPLICATION_JSON)
                .content(reserveBody(committed, 1)))
        .andExpect(status().isCreated());
    mvc.perform(post("/internal/v1/reservations/" + committed + "/commit"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.outcome").value("COMMITTED"));
    mvc.perform(post("/internal/v1/reservations/" + committed + "/release"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("TRANSITION_NOT_ALLOWED"))
        .andExpect(jsonPath("$.state").value("COMMITTED"));
    mvc.perform(post("/internal/v1/reservations/" + committed + "/reverse"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.outcome").value("REVERSED"));

    UUID late = UUID.randomUUID();
    mvc.perform(
            post("/internal/v1/reservations")
                .contentType(MediaType.APPLICATION_JSON)
                .content(reserveBody(late, 1)))
        .andExpect(status().isCreated());
    clock.advance(java.time.Duration.ofHours(1));
    mvc.perform(post("/internal/v1/reservations/" + late + "/commit"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("RESERVATION_EXPIRED"))
        .andExpect(jsonPath("$.state").value("EXPIRED"));

    mvc.perform(post("/internal/v1/reservations/" + UUID.randomUUID() + "/release"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.outcome").value("RELEASED"));
    mvc.perform(post("/internal/v1/reservations/" + UUID.randomUUID() + "/commit"))
        .andExpect(status().isNotFound());
  }
}
