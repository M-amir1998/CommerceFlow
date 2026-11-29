package io.github.mamir1998.commerceflow.product.adapter.out.persistence;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

/** Spring Data repository for single-row reads and writes. List queries use explicit SQL. */
interface ProductJpaRepository extends JpaRepository<ProductEntity, UUID> {

  Optional<ProductEntity> findBySku(String sku);

  List<ProductEntity> findBySkuIn(Collection<String> skus);
}
