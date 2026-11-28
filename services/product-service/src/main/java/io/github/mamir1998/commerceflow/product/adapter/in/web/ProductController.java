package io.github.mamir1998.commerceflow.product.adapter.in.web;

import io.github.mamir1998.commerceflow.product.adapter.in.web.ProductDtos.PageResponse;
import io.github.mamir1998.commerceflow.product.adapter.in.web.ProductDtos.ProductResponse;
import io.github.mamir1998.commerceflow.product.application.CatalogProperties;
import io.github.mamir1998.commerceflow.product.application.ProductCatalogService;
import io.github.mamir1998.commerceflow.product.application.ProductSearch;
import io.github.mamir1998.commerceflow.product.domain.Product;
import io.github.mamir1998.commerceflow.product.domain.ProductStatus;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Read-only catalog API. The public list shows active products only; single-product lookups return
 * inactive products too (with their status), because the order service must be able to see that a
 * product was deactivated.
 */
@RestController
@RequestMapping("/api/v1/products")
class ProductController {

  private final ProductCatalogService catalog;
  private final CatalogProperties properties;

  ProductController(ProductCatalogService catalog, CatalogProperties properties) {
    this.catalog = catalog;
    this.properties = properties;
  }

  @GetMapping
  PageResponse<ProductResponse> list(
      @RequestParam(required = false) String skuPrefix,
      @RequestParam(required = false) Long minPrice,
      @RequestParam(required = false) Long maxPrice,
      @RequestParam(required = false) String sort,
      @RequestParam(required = false) Integer page,
      @RequestParam(required = false) Integer size) {
    ProductSearch search =
        ProductSearch.fromRequest(
            ProductStatus.ACTIVE, skuPrefix, minPrice, maxPrice, sort, page, size, properties);
    return PageResponse.from(catalog.search(search));
  }

  @GetMapping("/{id}")
  ResponseEntity<ProductResponse> get(@PathVariable UUID id) {
    return withETag(catalog.get(id));
  }

  /** Lookup by business key; used by the order service to snapshot price and version. */
  @GetMapping("/by-sku/{sku}")
  ResponseEntity<ProductResponse> getBySku(@PathVariable String sku) {
    return withETag(catalog.getBySku(sku));
  }

  static ResponseEntity<ProductResponse> withETag(Product product) {
    return ResponseEntity.ok()
        .eTag(ETags.of(product.version()))
        .body(ProductResponse.from(product));
  }
}
