package io.github.mamir1998.commerceflow.product.adapter.in.web;

import io.github.mamir1998.commerceflow.product.adapter.in.web.ProductDtos.PageResponse;
import io.github.mamir1998.commerceflow.product.adapter.in.web.ProductDtos.ProductResponse;
import io.github.mamir1998.commerceflow.product.application.CachedProductReader;
import io.github.mamir1998.commerceflow.product.application.CatalogProperties;
import io.github.mamir1998.commerceflow.product.application.ProductCatalogService;
import io.github.mamir1998.commerceflow.product.application.ProductSearch;
import io.github.mamir1998.commerceflow.product.domain.Product;
import io.github.mamir1998.commerceflow.product.domain.ProductStatus;
import java.util.List;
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
 *
 * <p>{@code GET /{id}} is served through the read cache (bounded staleness, see
 * docs/architecture/caching.md). The SKU and batch lookups read PostgreSQL directly, because the
 * order service prices orders from them.
 */
@RestController
@RequestMapping("/api/v1/products")
class ProductController {

  private final ProductCatalogService catalog;
  private final CachedProductReader cached;
  private final CatalogProperties properties;

  ProductController(
      ProductCatalogService catalog, CachedProductReader cached, CatalogProperties properties) {
    this.catalog = catalog;
    this.cached = cached;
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
    return withETag(cached.get(id));
  }

  /** Lookup by business key; used by the order service to snapshot price and version. */
  @GetMapping("/by-sku/{sku}")
  ResponseEntity<ProductResponse> getBySku(@PathVariable String sku) {
    return withETag(catalog.getBySku(sku));
  }

  /** Products currently listed for the given SKUs, e.g. {@code ?skus=MUG-1,LAMP-1}. */
  record LookupResponse(List<ProductResponse> items) {
    LookupResponse {
      items = List.copyOf(items);
    }
  }

  @GetMapping("/lookup")
  LookupResponse lookup(@RequestParam List<String> skus) {
    return new LookupResponse(catalog.lookup(skus).stream().map(ProductResponse::from).toList());
  }

  static ResponseEntity<ProductResponse> withETag(Product product) {
    return ResponseEntity.ok()
        .eTag(ETags.of(product.version()))
        .body(ProductResponse.from(product));
  }
}
