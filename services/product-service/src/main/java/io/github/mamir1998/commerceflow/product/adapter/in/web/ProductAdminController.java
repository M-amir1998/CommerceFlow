package io.github.mamir1998.commerceflow.product.adapter.in.web;

import io.github.mamir1998.commerceflow.product.adapter.in.web.ProductDtos.CreateProductRequest;
import io.github.mamir1998.commerceflow.product.adapter.in.web.ProductDtos.PageResponse;
import io.github.mamir1998.commerceflow.product.adapter.in.web.ProductDtos.ProductResponse;
import io.github.mamir1998.commerceflow.product.adapter.in.web.ProductDtos.UpdateProductRequest;
import io.github.mamir1998.commerceflow.product.application.CatalogProperties;
import io.github.mamir1998.commerceflow.product.application.ProductCatalogService;
import io.github.mamir1998.commerceflow.product.application.ProductCommands.CreateProduct;
import io.github.mamir1998.commerceflow.product.application.ProductCommands.UpdateProduct;
import io.github.mamir1998.commerceflow.product.application.ProductSearch;
import io.github.mamir1998.commerceflow.product.domain.Product;
import io.github.mamir1998.commerceflow.product.domain.ProductStatus;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Catalog administration. Every modifying call except create requires {@code If-Match} with the
 * product's current ETag, so concurrent edits by two administrators cannot overwrite each other.
 *
 * <p>Authorization: these routes are reserved for the {@code catalog-admin} role. Authentication is
 * added in milestone 9 (OIDC resource server). Until then the service binds to loopback only.
 */
@RestController
@RequestMapping("/api/v1/admin/products")
class ProductAdminController {

  private final ProductCatalogService catalog;
  private final CatalogProperties properties;

  ProductAdminController(ProductCatalogService catalog, CatalogProperties properties) {
    this.catalog = catalog;
    this.properties = properties;
  }

  @PostMapping
  ResponseEntity<ProductResponse> create(@Valid @RequestBody CreateProductRequest request) {
    Product created =
        catalog.create(
            new CreateProduct(
                request.sku(),
                request.name(),
                request.price().amountMinor(),
                request.price().currency()));
    return ResponseEntity.created(URI.create("/api/v1/products/" + created.id()))
        .eTag(ETags.of(created.version()))
        .body(ProductResponse.from(created));
  }

  @PutMapping("/{id}")
  ResponseEntity<ProductResponse> update(
      @PathVariable UUID id,
      @RequestHeader(name = HttpHeaders.IF_MATCH, required = false) String ifMatch,
      @Valid @RequestBody UpdateProductRequest request) {
    long expectedVersion = ETags.parseIfMatch(ifMatch);
    Product updated =
        catalog.update(
            id,
            expectedVersion,
            new UpdateProduct(
                request.name(), request.price().amountMinor(), request.price().currency()));
    return ProductController.withETag(updated);
  }

  @PostMapping("/{id}/deactivate")
  ResponseEntity<ProductResponse> deactivate(
      @PathVariable UUID id,
      @RequestHeader(name = HttpHeaders.IF_MATCH, required = false) String ifMatch) {
    return ProductController.withETag(catalog.deactivate(id, ETags.parseIfMatch(ifMatch)));
  }

  @PostMapping("/{id}/activate")
  ResponseEntity<ProductResponse> activate(
      @PathVariable UUID id,
      @RequestHeader(name = HttpHeaders.IF_MATCH, required = false) String ifMatch) {
    return ProductController.withETag(catalog.activate(id, ETags.parseIfMatch(ifMatch)));
  }

  /** Admin listing: like the public list, but any status can be selected. */
  @GetMapping
  PageResponse<ProductResponse> list(
      @RequestParam(required = false) ProductStatus status,
      @RequestParam(required = false) String skuPrefix,
      @RequestParam(required = false) Long minPrice,
      @RequestParam(required = false) Long maxPrice,
      @RequestParam(required = false) String sort,
      @RequestParam(required = false) Integer page,
      @RequestParam(required = false) Integer size) {
    ProductSearch search =
        ProductSearch.fromRequest(
            status, skuPrefix, minPrice, maxPrice, sort, page, size, properties);
    return PageResponse.from(catalog.search(search));
  }
}
