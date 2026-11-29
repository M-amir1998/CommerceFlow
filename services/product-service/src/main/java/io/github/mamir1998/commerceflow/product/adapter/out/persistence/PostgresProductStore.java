package io.github.mamir1998.commerceflow.product.adapter.out.persistence;

import io.github.mamir1998.commerceflow.product.application.DuplicateSkuException;
import io.github.mamir1998.commerceflow.product.application.PageResult;
import io.github.mamir1998.commerceflow.product.application.ProductSearch;
import io.github.mamir1998.commerceflow.product.application.ProductStore;
import io.github.mamir1998.commerceflow.product.application.StaleVersionException;
import io.github.mamir1998.commerceflow.product.domain.Money;
import io.github.mamir1998.commerceflow.product.domain.Product;
import io.github.mamir1998.commerceflow.product.domain.ProductStatus;
import io.github.mamir1998.commerceflow.product.domain.Sku;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Repository;

/**
 * PostgreSQL implementation of {@link ProductStore}.
 *
 * <ul>
 *   <li>Single-row reads and writes use JPA, which provides optimistic locking through
 *       {@code @Version}.
 *   <li>List queries use explicit SQL through {@link JdbcClient}. The statement is assembled only
 *       from fixed fragments and allowlisted column names; every user value is a bound parameter.
 *       This keeps the SQL predictable, which makes it easy to {@code EXPLAIN}, and avoids N+1
 *       queries because one statement returns the page and one returns the count.
 * </ul>
 */
@Repository
class PostgresProductStore implements ProductStore {

  private static final String UNIQUE_SKU_CONSTRAINT = "uq_product_sku";

  private final ProductJpaRepository jpa;
  private final JdbcClient jdbc;

  PostgresProductStore(ProductJpaRepository jpa, JdbcClient jdbc) {
    this.jpa = jpa;
    this.jdbc = jdbc;
  }

  @Override
  public Optional<Product> findById(UUID id) {
    return jpa.findById(id).map(PostgresProductStore::toDomain);
  }

  @Override
  public Optional<Product> findBySku(Sku sku) {
    return jpa.findBySku(sku.value()).map(PostgresProductStore::toDomain);
  }

  @Override
  public List<Product> findBySkus(List<Sku> skus) {
    return jpa.findBySkuIn(skus.stream().map(Sku::value).toList()).stream()
        .map(PostgresProductStore::toDomain)
        .toList();
  }

  @Override
  public Product insert(Product product) {
    ProductEntity entity =
        new ProductEntity(
            product.id(),
            product.sku().value(),
            product.name(),
            product.price().minorUnits(),
            product.price().currency().getCurrencyCode(),
            product.status(),
            product.createdAt(),
            product.updatedAt());
    try {
      // Flush now so a unique-constraint violation surfaces here, as a typed exception,
      // rather than at commit time.
      return toDomain(jpa.saveAndFlush(entity));
    } catch (DataIntegrityViolationException e) {
      if (mentionsConstraint(e, UNIQUE_SKU_CONSTRAINT)) {
        throw new DuplicateSkuException(product.sku());
      }
      throw e;
    }
  }

  @Override
  public Product update(Product product, long expectedVersion) {
    ProductEntity entity =
        jpa.findById(product.id())
            .orElseThrow(() -> new StaleVersionException(product.id(), expectedVersion));
    if (entity.getVersion() == null || entity.getVersion() != expectedVersion) {
      throw new StaleVersionException(product.id(), expectedVersion);
    }
    entity.applyChanges(
        product.name(),
        product.price().minorUnits(),
        product.price().currency().getCurrencyCode(),
        product.status(),
        product.updatedAt());
    try {
      // UPDATE product SET ..., version = version + 1 WHERE id = ? AND version = ?
      jpa.flush();
    } catch (ObjectOptimisticLockingFailureException e) {
      throw new StaleVersionException(product.id(), expectedVersion);
    }
    return toDomain(entity);
  }

  @Override
  public PageResult<Product> search(ProductSearch search) {
    StringBuilder where = new StringBuilder(" WHERE 1 = 1");
    Map<String, Object> params = new HashMap<>();
    search
        .status()
        .ifPresent(
            status -> {
              where.append(" AND status = :status");
              params.put("status", status.name());
            });
    search
        .skuPrefix()
        .ifPresent(
            prefix -> {
              // The prefix is validated against [A-Z0-9-], so it cannot contain LIKE wildcards.
              where.append(" AND sku LIKE :skuPrefix");
              params.put("skuPrefix", prefix + "%");
            });
    search
        .minPriceMinor()
        .ifPresent(
            min -> {
              where.append(" AND price_minor >= :minPrice");
              params.put("minPrice", min);
            });
    search
        .maxPriceMinor()
        .ifPresent(
            max -> {
              where.append(" AND price_minor <= :maxPrice");
              params.put("maxPrice", max);
            });

    String direction = search.direction() == ProductSearch.SortDirection.ASC ? "ASC" : "DESC";
    String sql =
        "SELECT id, sku, name, price_minor, currency, status, version, created_at, updated_at"
            + " FROM product"
            + where
            + " ORDER BY "
            + search.sortField().column()
            + " "
            + direction
            + ", id "
            + direction
            + " LIMIT :limit OFFSET :offset";

    Map<String, Object> pageParams = new HashMap<>(params);
    pageParams.put("limit", search.size());
    pageParams.put("offset", search.offset());

    List<Product> items =
        new ArrayList<>(jdbc.sql(sql).params(pageParams).query((rs, rowNum) -> fromRow(rs)).list());
    long total =
        jdbc.sql("SELECT count(*) FROM product" + where).params(params).query(Long.class).single();
    return new PageResult<>(items, search.page(), search.size(), total);
  }

  private static Product fromRow(ResultSet rs) throws SQLException {
    return Product.restore(
        rs.getObject("id", UUID.class),
        new Sku(rs.getString("sku")),
        rs.getString("name"),
        Money.ofMinor(rs.getLong("price_minor"), rs.getString("currency")),
        ProductStatus.valueOf(rs.getString("status")),
        rs.getLong("version"),
        rs.getObject("created_at", OffsetDateTime.class).toInstant(),
        rs.getObject("updated_at", OffsetDateTime.class).toInstant());
  }

  private static Product toDomain(ProductEntity e) {
    return Product.restore(
        e.getId(),
        new Sku(e.getSku()),
        e.getName(),
        Money.ofMinor(e.getPriceMinor(), e.getCurrency()),
        e.getStatus(),
        e.getVersion(),
        e.getCreatedAt(),
        e.getUpdatedAt());
  }

  private static boolean mentionsConstraint(Throwable error, String constraint) {
    for (Throwable t = error; t != null; t = t.getCause()) {
      if (t.getMessage() != null && t.getMessage().contains(constraint)) {
        return true;
      }
    }
    return false;
  }
}
