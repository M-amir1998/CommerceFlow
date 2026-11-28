# Catalog query plans: before and after the listing indexes

A measured `EXPLAIN (ANALYZE, BUFFERS)` study of the SQL that `PostgresProductStore` issues for
`GET /api/v1/products`. It compares migration V1 only (primary key and unique SKU index) with V1
plus V2 (the three `(status, sort column, id)` listing indexes).

> Single run on a developer laptop with synthetic data. These numbers show **relative** plan
> behaviour on this machine. They are not capacity figures and must not be read as production
> latency.

## How to reproduce

```bash
scripts/init-env.sh && docker compose up -d --wait postgres
scripts/catalog-query-plans.sh 200000 5     # rows, repetitions per query
```

The script creates a throwaway database (`catalog_plans`), applies the real migration files,
generates the data with a fixed `setseed`, measures, and drops the database again. The service's
own `catalog` database is not touched.

## Setup of the recorded run

| | |
|---|---|
| Run id | [`20261128T232911Z`](../../results/catalog-plans-20261128T232911Z/) (manifest, `timings.csv`, full plans) |
| Code | `0b2afb4` |
| PostgreSQL | 18.7 (Compose container; `shared_buffers=128MB`, memory limit 512M, 1 CPU) |
| Host | Windows 11, Docker Desktop (WSL2), 12 logical CPUs |
| Data | 200,000 synthetic products, 179,584 `ACTIVE`, prices 1.00 to 999.99 EUR, `created_at` spread over 700 days; table plus indexes 72 MB |
| Method | Each query 5 times per phase, warm cache (`Buffers` show `shared hit` only, no `read`); parameters inlined |

## Results (execution time, ms)

| Query (`status = 'ACTIVE'`, `LIMIT 20`) | V1 only: median [min-max] | V1 + V2: median [min-max] | Plan without V2 | Plan with V2 |
|---|---|---|---|---|
| Newest first (`ORDER BY created_at DESC, id DESC`) | 16.42 [16.34-17.55] | 0.117 [0.104-0.123] | Parallel Seq Scan, Sort, Gather Merge | Index Scan Backward `ix_product_status_created` |
| Price 10-50 EUR, most expensive first | 10.58 [10.44-15.58] | 0.115 [0.114-0.181] | Parallel Seq Scan, Sort | Index Scan Backward `ix_product_status_price` |
| By name (`ORDER BY name, id`) | 18.48 [18.05-23.66] | 0.113 [0.108-1.982] | Parallel Seq Scan, Sort | Index Scan `ix_product_status_name` |
| Deep page (`OFFSET 10000`, newest first) | 69.06 [35.80-104.12] | 5.141 [4.853-6.899] | Parallel Seq Scan, Sort | Index Scan Backward (walks 10,020 entries) |
| SKU prefix `GEN-00123%` | 0.10 [0.10-0.10] | 0.104 [0.098-0.210] | Index Scan `uq_product_sku` | unchanged |
| `count(*)` for `totalItems` | 13.86 [13.51-14.07] | 14.11 [13.68-17.14] | Parallel Seq Scan, aggregate | unchanged |

## What the measurements show

1. **Sorted first pages improve by about 100x** (16 ms to 0.12 ms here). Without a matching
   index, PostgreSQL must read every active row, sort it and keep the top 20. With an index on
   `(status, sort column, id)` it reads rows already in order and stops after 20. A `DESC` sort
   uses the same ascending index scanned backwards.
2. **Deep `OFFSET` still costs linear work.** The index makes page 500 about 13x cheaper, but
   PostgreSQL still walks and discards 10,000 index entries. This is why `max-page-number` caps
   offsets, and why order history (milestone 4) will use keyset pagination
   (`WHERE (created_at, id) < (:lastCreatedAt, :lastId)`).
3. **The SKU prefix filter needed no new index.** The `COLLATE "C"` choice in V1 lets the unique
   SKU index serve `LIKE 'PREFIX%'` directly.
4. **`count(*)` is now the dominant per-request cost**, and indexes do not help it. Counting
   about 180k matching rows means touching them (here a parallel sequential scan) regardless of
   the listing indexes. Every list response pays roughly 14 ms for `totalItems` even though the
   page itself takes 0.1 ms. Options, not yet implemented: return `hasNext` (fetch `size + 1`
   rows) instead of an exact total, cache the count, or report an estimate. This is a
   recorded trade-off, not a fixed problem.
5. **Variance is visible.** The unindexed deep-offset query ranged from 36 to 104 ms across 5
   runs. Parallel-worker scheduling on a 1-CPU container limit is a likely cause, but this run
   did not isolate it.

## Limitations

- One run of 5 repetitions on one machine, with a warm cache. Cold-cache behaviour (`shared
  read`) was not measured.
- The parameters are inlined. JDBC prepared statements can switch to a generic plan after five
  executions. For these simple predicates the chosen indexes are the same, but this was not
  measured separately.
- 200k rows with 90% active is a single synthetic distribution. Highly selective filters, for
  example a narrow price band over a huge catalog, could favour different plans.
