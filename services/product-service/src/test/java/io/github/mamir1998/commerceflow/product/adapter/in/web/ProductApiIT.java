package io.github.mamir1998.commerceflow.product.adapter.in.web;

import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.mamir1998.commerceflow.product.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/** Full product lifecycle over HTTP against real PostgreSQL. */
@AutoConfigureMockMvc
@WithMockUser(roles = "catalog-admin")
class ProductApiIT extends PostgresIntegrationTest {

  @Autowired private MockMvc mvc;
  @Autowired private JdbcClient jdbc;

  @BeforeEach
  void cleanTable() {
    jdbc.sql("DELETE FROM product").update();
  }

  @Test
  void productLifecycleWithOptimisticLocking() throws Exception {
    MvcResult created =
        mvc.perform(
                post("/api/v1/admin/products")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        """
                        {"sku": "lamp-07", "name": "Desk lamp",
                         "price": {"amountMinor": 3999, "currency": "EUR"}}
                        """))
            .andExpect(status().isCreated())
            .andExpect(header().string("ETag", "\"0\""))
            .andExpect(jsonPath("$.sku").value("LAMP-07"))
            .andReturn();
    String location = created.getResponse().getHeader("Location");
    String id = location.substring(location.lastIndexOf('/') + 1);

    mvc.perform(get(location))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("ACTIVE"))
        .andExpect(jsonPath("$.price.amountMinor").value(3999));
    mvc.perform(get("/api/v1/products/by-sku/LAMP-07"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.id").value(id));

    String update =
        """
        {"name": "Desk lamp (warm)", "price": {"amountMinor": 4499, "currency": "EUR"}}
        """;
    mvc.perform(
            put("/api/v1/admin/products/" + id)
                .header("If-Match", "\"0\"")
                .contentType(MediaType.APPLICATION_JSON)
                .content(update))
        .andExpect(status().isOk())
        .andExpect(header().string("ETag", "\"1\""))
        .andExpect(jsonPath("$.price.amountMinor").value(4499));

    // A second admin still holding version 0 must not overwrite the change.
    mvc.perform(
            put("/api/v1/admin/products/" + id)
                .header("If-Match", "\"0\"")
                .contentType(MediaType.APPLICATION_JSON)
                .content(update))
        .andExpect(status().isPreconditionFailed())
        .andExpect(jsonPath("$.code").value("STALE_VERSION"));

    mvc.perform(post("/api/v1/admin/products/" + id + "/deactivate").header("If-Match", "\"1\""))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("INACTIVE"))
        .andExpect(header().string("ETag", "\"2\""));

    mvc.perform(get("/api/v1/products"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[*].id", not(hasItem(id))));
    mvc.perform(get("/api/v1/admin/products").param("status", "INACTIVE"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[*].id", hasItem(id)))
        .andExpect(jsonPath("$.totalItems").value(1));
  }

  @Test
  void lookupReturnsKnownSkusInOneCallAndOmitsUnknownOnes() throws Exception {
    for (String sku : new String[] {"LOOK-1", "LOOK-2"}) {
      mvc.perform(
              post("/api/v1/admin/products")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(
                      "{\"sku\": \""
                          + sku
                          + "\", \"name\": \"x\","
                          + " \"price\": {\"amountMinor\": 250, \"currency\": \"EUR\"}}"))
          .andExpect(status().isCreated());
    }
    mvc.perform(get("/api/v1/products/lookup").param("skus", "look-1,LOOK-2,NOPE-9"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(2))
        .andExpect(jsonPath("$.items[0].price.amountMinor").value(250));
    mvc.perform(get("/api/v1/products/lookup").param("skus", ""))
        .andExpect(status().isBadRequest());
  }

  @Test
  void duplicateSkuOverHttpIs409() throws Exception {
    String body =
        """
        {"sku": "DUP-1", "name": "First", "price": {"amountMinor": 100, "currency": "EUR"}}
        """;
    mvc.perform(
            post("/api/v1/admin/products").contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isCreated());
    mvc.perform(
            post("/api/v1/admin/products").contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("DUPLICATE_SKU"));
  }

  @Test
  void healthEndpointReportsUpWithoutDetails() throws Exception {
    mvc.perform(get("/actuator/health"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("UP"))
        .andExpect(jsonPath("$.components").doesNotExist());
  }
}
