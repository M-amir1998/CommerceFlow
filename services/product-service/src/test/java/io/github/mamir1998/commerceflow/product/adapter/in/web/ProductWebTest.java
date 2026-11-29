package io.github.mamir1998.commerceflow.product.adapter.in.web;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.mamir1998.commerceflow.product.application.CachedProductReader;
import io.github.mamir1998.commerceflow.product.application.CatalogProperties;
import io.github.mamir1998.commerceflow.product.application.DuplicateSkuException;
import io.github.mamir1998.commerceflow.product.application.ProductCache;
import io.github.mamir1998.commerceflow.product.application.ProductCatalogService;
import io.github.mamir1998.commerceflow.product.application.ProductNotFoundException;
import io.github.mamir1998.commerceflow.product.application.StaleVersionException;
import io.github.mamir1998.commerceflow.product.domain.Money;
import io.github.mamir1998.commerceflow.product.domain.Product;
import io.github.mamir1998.commerceflow.product.domain.ProductStatus;
import io.github.mamir1998.commerceflow.product.domain.Sku;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Web-layer contract: status codes, problem details, validation and header handling. The service is
 * mocked; persistence is covered by the *IT tests.
 */
// Web contract only; route security is covered by ProductSecurityIT.
@AutoConfigureMockMvc(addFilters = false)
@WebMvcTest(controllers = {ProductController.class, ProductAdminController.class})
@Import(ProductWebTest.Limits.class)
class ProductWebTest {

  private static final UUID ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
  private static final Instant T = Instant.parse("2026-03-01T12:00:00Z");
  private static final String VALID_BODY =
      """
      {"sku": "MUG-01", "name": "Blue mug", "price": {"amountMinor": 1299, "currency": "EUR"}}
      """;

  @TestConfiguration
  static class Limits {
    @Bean
    CatalogProperties catalogProperties() {
      return new CatalogProperties("EUR", 20, 100, 1000);
    }

    /** The real reader without a cache, delegating to the mocked service. */
    @Bean
    CachedProductReader cachedProductReader(ProductCatalogService catalog) {
      return new CachedProductReader(catalog, ProductCache.NONE);
    }
  }

  @Autowired private MockMvc mvc;
  @MockitoBean private ProductCatalogService catalog;

  private static Product mug(long version) {
    return Product.restore(
        ID,
        Sku.of("MUG-01"),
        "Blue mug",
        Money.ofMinor(1299, "EUR"),
        ProductStatus.ACTIVE,
        version,
        T,
        T);
  }

  @Test
  void createReturns201WithLocationAndETag() throws Exception {
    when(catalog.create(any())).thenReturn(mug(0));

    mvc.perform(
            post("/api/v1/admin/products")
                .contentType(MediaType.APPLICATION_JSON)
                .content(VALID_BODY))
        .andExpect(status().isCreated())
        .andExpect(header().string("Location", "/api/v1/products/" + ID))
        .andExpect(header().string("ETag", "\"0\""))
        .andExpect(jsonPath("$.sku").value("MUG-01"))
        .andExpect(jsonPath("$.price.amountMinor").value(1299))
        .andExpect(jsonPath("$.price.currency").value("EUR"));
  }

  @Test
  void validationErrorsListFieldsAsProblemDetails() throws Exception {
    mvc.perform(
            post("/api/v1/admin/products")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """
                    {"sku": "", "name": "Mug", "price": {"amountMinor": -5, "currency": "eur"}}
                    """))
        .andExpect(status().isBadRequest())
        .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
        .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
        .andExpect(jsonPath("$.errors", hasSize(3)));
    verify(catalog, never()).create(any());
  }

  @Test
  void unknownJsonPropertiesAreRejectedToPreventMassAssignment() throws Exception {
    mvc.perform(
            post("/api/v1/admin/products")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """
                    {"sku": "MUG-01", "name": "Mug", "status": "INACTIVE", "version": 99,
                     "price": {"amountMinor": 1299, "currency": "EUR"}}
                    """))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("BAD_REQUEST"))
        // The parser's message (which quotes the input) must not be echoed back.
        .andExpect(content().string(not(containsString("version"))));
    verify(catalog, never()).create(any());
  }

  @Test
  void malformedJsonIs400() throws Exception {
    mvc.perform(
            post("/api/v1/admin/products").contentType(MediaType.APPLICATION_JSON).content("{nope"))
        .andExpect(status().isBadRequest());
  }

  @Test
  void duplicateSkuIs409() throws Exception {
    when(catalog.create(any())).thenThrow(new DuplicateSkuException(Sku.of("MUG-01")));

    mvc.perform(
            post("/api/v1/admin/products")
                .contentType(MediaType.APPLICATION_JSON)
                .content(VALID_BODY))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("DUPLICATE_SKU"))
        .andExpect(jsonPath("$.type").value("urn:commerceflow:problem:duplicate-sku"));
  }

  @Test
  void updateWithoutIfMatchIs428AndDoesNotCallService() throws Exception {
    mvc.perform(
            put("/api/v1/admin/products/" + ID)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """
                    {"name": "Red mug", "price": {"amountMinor": 1499, "currency": "EUR"}}
                    """))
        .andExpect(status().isPreconditionRequired())
        .andExpect(jsonPath("$.code").value("PRECONDITION_REQUIRED"));
    verify(catalog, never()).update(any(), anyLong(), any());
  }

  @Test
  void malformedIfMatchIs400() throws Exception {
    mvc.perform(post("/api/v1/admin/products/" + ID + "/deactivate").header("If-Match", "W/\"1\""))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("INVALID_IF_MATCH"));
  }

  @Test
  void staleIfMatchIs412() throws Exception {
    when(catalog.deactivate(ID, 3)).thenThrow(new StaleVersionException(ID, 3));

    mvc.perform(post("/api/v1/admin/products/" + ID + "/deactivate").header("If-Match", "\"3\""))
        .andExpect(status().isPreconditionFailed())
        .andExpect(jsonPath("$.code").value("STALE_VERSION"));
  }

  @Test
  void updatePassesParsedVersionToService() throws Exception {
    when(catalog.update(eq(ID), eq(4L), any())).thenReturn(mug(5));

    mvc.perform(
            put("/api/v1/admin/products/" + ID)
                .header("If-Match", "\"4\"")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """
                    {"name": "Red mug", "price": {"amountMinor": 1499, "currency": "EUR"}}
                    """))
        .andExpect(status().isOk())
        .andExpect(header().string("ETag", "\"5\""));
  }

  @Test
  void unknownProductIs404Problem() throws Exception {
    when(catalog.get(ID)).thenThrow(new ProductNotFoundException("id " + ID));

    mvc.perform(get("/api/v1/products/" + ID))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("PRODUCT_NOT_FOUND"));
  }

  @Test
  void invalidPathVariableIs400() throws Exception {
    mvc.perform(get("/api/v1/products/not-a-uuid")).andExpect(status().isBadRequest());
  }

  @Test
  void unsupportedSortAndOversizedPagesAre400BeforeReachingTheService() throws Exception {
    mvc.perform(get("/api/v1/products").param("sort", "password,asc"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("INVALID_QUERY"));
    mvc.perform(get("/api/v1/products").param("size", "101")).andExpect(status().isBadRequest());
    verify(catalog, never()).search(any());
  }

  @Test
  void unexpectedErrorsAreGeneric500WithoutInternals() throws Exception {
    when(catalog.get(ID)).thenThrow(new IllegalStateException("connection to 10.0.0.5 refused"));

    mvc.perform(get("/api/v1/products/" + ID))
        .andExpect(status().isInternalServerError())
        .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
        .andExpect(content().string(not(containsString("10.0.0.5"))))
        .andExpect(content().string(not(containsString("IllegalStateException"))));
  }
}
