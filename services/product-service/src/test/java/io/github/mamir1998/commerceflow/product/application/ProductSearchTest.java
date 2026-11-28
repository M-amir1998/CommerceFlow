package io.github.mamir1998.commerceflow.product.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.mamir1998.commerceflow.product.application.ProductSearch.SortDirection;
import io.github.mamir1998.commerceflow.product.application.ProductSearch.SortField;
import io.github.mamir1998.commerceflow.product.domain.ProductStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ProductSearchTest {

  private static final CatalogProperties LIMITS = new CatalogProperties("EUR", 20, 100, 1000);

  private static ProductSearch parse(String sort, Integer page, Integer size) {
    return ProductSearch.fromRequest(
        ProductStatus.ACTIVE, null, null, null, sort, page, size, LIMITS);
  }

  @Test
  void defaultsToNewestFirstWithConfiguredPageSize() {
    ProductSearch search = parse(null, null, null);

    assertThat(search.sortField()).isEqualTo(SortField.CREATED_AT);
    assertThat(search.direction()).isEqualTo(SortDirection.DESC);
    assertThat(search.page()).isZero();
    assertThat(search.size()).isEqualTo(20);
    assertThat(search.offset()).isZero();
  }

  @Test
  void parsesAllowlistedSortFieldsAndDirections() {
    assertThat(parse("price,desc", 2, 10))
        .satisfies(
            s -> {
              assertThat(s.sortField().column()).isEqualTo("price_minor");
              assertThat(s.direction()).isEqualTo(SortDirection.DESC);
              assertThat(s.offset()).isEqualTo(20);
            });
    assertThat(parse("name", null, null).direction()).isEqualTo(SortDirection.ASC);
    assertThat(parse("sku,ASC", null, null).sortField()).isEqualTo(SortField.SKU);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"password", "price_minor", "price;drop table product", "price,sideways", "a,b,c"})
  void rejectsSortValuesOutsideTheAllowlist(String sort) {
    assertThatThrownBy(() -> parse(sort, null, null))
        .isInstanceOf(InvalidQueryException.class)
        .extracting(e -> ((InvalidQueryException) e).parameter())
        .isEqualTo("sort");
  }

  @Test
  void boundsPageAndSize() {
    assertThatThrownBy(() -> parse(null, -1, null)).isInstanceOf(InvalidQueryException.class);
    assertThatThrownBy(() -> parse(null, 1001, null)).isInstanceOf(InvalidQueryException.class);
    assertThatThrownBy(() -> parse(null, null, 0)).isInstanceOf(InvalidQueryException.class);
    assertThatThrownBy(() -> parse(null, null, 101)).isInstanceOf(InvalidQueryException.class);
    assertThat(parse(null, 1000, 100).offset()).isEqualTo(100_000);
  }

  @Test
  void validatesFilters() {
    assertThat(
            ProductSearch.fromRequest(null, " mug-", 100L, 200L, null, null, null, LIMITS)
                .skuPrefix())
        .contains("MUG-");
    assertThatThrownBy(
            () -> ProductSearch.fromRequest(null, "MUG%", null, null, null, null, null, LIMITS))
        .isInstanceOf(InvalidQueryException.class);
    assertThatThrownBy(
            () -> ProductSearch.fromRequest(null, null, 300L, 200L, null, null, null, LIMITS))
        .isInstanceOf(InvalidQueryException.class);
    assertThatThrownBy(
            () -> ProductSearch.fromRequest(null, null, -1L, null, null, null, null, LIMITS))
        .isInstanceOf(InvalidQueryException.class);
  }

  @Test
  void pageResultComputesTotalPages() {
    assertThat(new PageResult<>(java.util.List.of(), 0, 20, 0).totalPages()).isZero();
    assertThat(new PageResult<>(java.util.List.of(), 0, 20, 41).totalPages()).isEqualTo(3);
  }
}
