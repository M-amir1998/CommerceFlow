#!/usr/bin/env bash
# Catalog query-plan study: EXPLAIN (ANALYZE, BUFFERS) of the product-service list queries on
# synthetic data, before and after the V2 listing indexes.
#
# Uses the Compose PostgreSQL (docker compose up -d --wait postgres) and a THROWAWAY database
# named catalog_plans that is created and dropped by this script. The real catalog database is
# never touched. Output: results/catalog-plans-<run-id>/ (manifest, timings.csv, plan text).
#
#   scripts/catalog-query-plans.sh [rows=200000] [repeats=5]
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

ROWS="${1:-200000}"
REPEATS="${2:-5}"
SEED="0.42"
DB="catalog_plans"
RUN_ID="$(date -u +%Y%m%dT%H%M%SZ)"
OUT="results/catalog-plans-$RUN_ID"
MIGRATIONS="services/product-service/src/main/resources/db/migration"

[[ -f .env ]] || { echo "Missing .env (run scripts/init-env.sh)" >&2; exit 1; }
set -a; . ./.env; set +a
ADMIN="${POSTGRES_ADMIN_USER:-cf_admin}"

psql_admin() { docker compose exec -T postgres psql -v ON_ERROR_STOP=1 -X -q -U "$ADMIN" "$@"; }
psql_db() { psql_admin -d "$DB" "$@"; }

docker compose exec -T postgres pg_isready -U "$ADMIN" >/dev/null || { echo "PostgreSQL not ready" >&2; exit 1; }
mkdir -p "$OUT"

echo "Creating throwaway database $DB"
psql_admin -d postgres -c "DROP DATABASE IF EXISTS $DB" -c "CREATE DATABASE $DB"
trap 'psql_admin -d postgres -c "DROP DATABASE IF EXISTS '"$DB"'" >/dev/null 2>&1 || true' EXIT

psql_db < "$MIGRATIONS/V1__create_product.sql"

echo "Generating $ROWS synthetic products (seed $SEED)"
psql_db <<SQL
SELECT setseed($SEED);
INSERT INTO product (id, sku, name, price_minor, currency, status, version, created_at, updated_at)
SELECT gen_random_uuid(),
       'GEN-' || lpad(i::text, 7, '0'),
       'Product ' || substr(md5(i::text), 1, 12),
       100 + floor(random() * 99900)::bigint,
       'EUR',
       CASE WHEN random() < 0.9 THEN 'ACTIVE' ELSE 'INACTIVE' END,
       0,
       ts, ts
FROM generate_series(1, $ROWS) AS i,
     LATERAL (SELECT timestamptz '2025-01-01' + random() * interval '700 days' AS ts) t;
VACUUM ANALYZE product;
SQL

# The exact statements PostgresProductStore issues (parameters inlined; for the first five
# executions of a JDBC prepared statement PostgreSQL also plans with the actual values).
COLS="id, sku, name, price_minor, currency, status, version, created_at, updated_at"
declare -a NAMES=(default_newest price_range_desc sku_prefix deep_offset name_sort count_active)
declare -a QUERIES=(
  "SELECT $COLS FROM product WHERE 1 = 1 AND status = 'ACTIVE' ORDER BY created_at DESC, id DESC LIMIT 20 OFFSET 0"
  "SELECT $COLS FROM product WHERE 1 = 1 AND status = 'ACTIVE' AND price_minor >= 1000 AND price_minor <= 5000 ORDER BY price_minor DESC, id DESC LIMIT 20 OFFSET 0"
  "SELECT $COLS FROM product WHERE 1 = 1 AND status = 'ACTIVE' AND sku LIKE 'GEN-00123%' ORDER BY sku ASC, id ASC LIMIT 20 OFFSET 0"
  "SELECT $COLS FROM product WHERE 1 = 1 AND status = 'ACTIVE' ORDER BY created_at DESC, id DESC LIMIT 20 OFFSET 10000"
  "SELECT $COLS FROM product WHERE 1 = 1 AND status = 'ACTIVE' ORDER BY name ASC, id ASC LIMIT 20 OFFSET 0"
  "SELECT count(*) FROM product WHERE 1 = 1 AND status = 'ACTIVE'"
)

echo "phase,query,run,execution_ms,planning_ms,shared_hit,shared_read" > "$OUT/timings.csv"

measure() {
  local phase="$1"
  for idx in "${!NAMES[@]}"; do
    local name="${NAMES[$idx]}" sql="${QUERIES[$idx]}"
    for run in $(seq 1 "$REPEATS"); do
      plan="$(psql_db -At -c "EXPLAIN (ANALYZE, BUFFERS, SETTINGS) $sql")"
      if [[ "$run" == 1 ]]; then
        # Separator before (not after) each block, so the file never ends with a blank line.
        { [[ -s "$OUT/plans-$phase.txt" ]] && echo; echo "### $phase / $name"; echo "$sql"; echo; echo "$plan"; } >> "$OUT/plans-$phase.txt"
      fi
      exec_ms="$(grep -oE 'Execution Time: [0-9.]+' <<<"$plan" | grep -oE '[0-9.]+$')"
      plan_ms="$(grep -oE 'Planning Time: [0-9.]+' <<<"$plan" | grep -oE '[0-9.]+$')"
      top="$(grep -m1 -oE 'Buffers: shared( hit=[0-9]+)?( read=[0-9]+)?' <<<"$plan" || true)"
      hit="$(grep -oE 'hit=[0-9]+' <<<"$top" | cut -d= -f2 || true)"
      read="$(grep -oE 'read=[0-9]+' <<<"$top" | cut -d= -f2 || true)"
      echo "$phase,$name,$run,$exec_ms,$plan_ms,${hit:-0},${read:-0}" >> "$OUT/timings.csv"
    done
  done
}

echo "Measuring without listing indexes (V1 only)"
measure before

echo "Applying V2 listing indexes"
psql_db < "$MIGRATIONS/V2__index_product_listing.sql"
psql_db -c "ANALYZE product"
echo "Measuring with listing indexes (V1 + V2)"
measure after

pg_version="$(psql_db -At -c 'SHOW server_version')"
table_size="$(psql_db -At -c "SELECT pg_size_pretty(pg_total_relation_size('product'))")"
active_rows="$(psql_db -At -c "SELECT count(*) FROM product WHERE status = 'ACTIVE'")"
cat > "$OUT/manifest.json" <<JSON
{
  "study": "catalog-query-plans",
  "run_id": "$RUN_ID",
  "git_sha": "$(git rev-parse HEAD)",
  "rows": $ROWS,
  "active_rows": $active_rows,
  "repeats_per_query": $REPEATS,
  "random_seed": $SEED,
  "postgres_server_version": "$pg_version",
  "postgres_settings": "shared_buffers=128MB, container memory limit 512M, cpus 1.0",
  "table_size_with_indexes": "$table_size",
  "host": "$(uname -s) $(uname -m)",
  "data": "synthetic products only"
}
JSON
echo "Results written to $OUT"
