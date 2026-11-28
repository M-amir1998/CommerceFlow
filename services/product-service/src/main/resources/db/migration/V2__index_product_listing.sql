-- Indexes for the list endpoint. Every list query filters by status and orders by one
-- allowlisted column plus id (a unique tie-breaker that keeps paging stable). Each index
-- matches one (status, sort column, id) combination, so PostgreSQL can read rows already in
-- order and stop after LIMIT rows instead of sorting the whole table.
-- Measured effect: docs/benchmarks/catalog-query-plans.md.

CREATE INDEX ix_product_status_created ON product (status, created_at, id);
CREATE INDEX ix_product_status_price   ON product (status, price_minor, id);
CREATE INDEX ix_product_status_name    ON product (status, name, id);
-- Sorting by SKU, and SKU prefix filters, use the unique index uq_product_sku.
