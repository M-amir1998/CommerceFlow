package io.github.mamir1998.commerceflow.product.application;

import java.util.List;
import java.util.function.Function;

/**
 * One page of results with enough information for a client to navigate.
 *
 * @param items the page content (immutable copy)
 * @param page zero-based page number
 * @param size requested page size
 * @param totalItems number of matching items across all pages
 */
public record PageResult<T>(List<T> items, int page, int size, long totalItems) {

  public PageResult {
    items = List.copyOf(items);
  }

  public long totalPages() {
    return totalItems == 0 ? 0 : (totalItems + size - 1) / size;
  }

  public <R> PageResult<R> map(Function<? super T, ? extends R> mapper) {
    return new PageResult<>(items.stream().<R>map(mapper).toList(), page, size, totalItems);
  }
}
