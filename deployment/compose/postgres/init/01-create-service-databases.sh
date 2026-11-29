#!/bin/sh
# Creates one logical database per service, each owned by its own non-superuser login role.
# Services cannot connect to each other's databases: CONNECT is revoked from PUBLIC.
#
# Idempotent: it runs automatically on first start of an empty volume (postgres entrypoint), and
# scripts/provision-databases.sh re-runs it against an existing volume to add databases introduced
# by later milestones. Existing roles keep their passwords, and existing databases are left alone.
set -eu

create_service_db() {
  db="$1"
  role="$2"
  password="$3"
  # psql variables (:"x" identifier, :'x' literal) keep values out of the SQL text.
  # \gexec runs CREATE DATABASE, which cannot run inside a DO block, only when it is missing.
  psql -v ON_ERROR_STOP=1 -X -q --username "$POSTGRES_USER" --dbname postgres \
    -v db="$db" -v role="$role" -v password="$password" <<'SQL'
SELECT format('CREATE ROLE %I LOGIN PASSWORD %L NOSUPERUSER NOCREATEDB NOCREATEROLE', :'role', :'password')
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = :'role')
\gexec
SELECT format('CREATE DATABASE %I OWNER %I', :'db', :'role')
WHERE NOT EXISTS (SELECT 1 FROM pg_database WHERE datname = :'db')
\gexec
SELECT format('REVOKE ALL ON DATABASE %I FROM PUBLIC', :'db')
\gexec
SQL
  echo "database $db ready (owner $role)"
}

create_service_db catalog catalog_app "${CATALOG_DB_PASSWORD:?CATALOG_DB_PASSWORD is required}"
create_service_db inventory inventory_app "${INVENTORY_DB_PASSWORD:?INVENTORY_DB_PASSWORD is required}"
create_service_db orders orders_app "${ORDERS_DB_PASSWORD:?ORDERS_DB_PASSWORD is required}"
create_service_db payments payments_app "${PAYMENTS_DB_PASSWORD:?PAYMENTS_DB_PASSWORD is required}"
create_service_db notifications notifications_app "${NOTIFICATIONS_DB_PASSWORD:?NOTIFICATIONS_DB_PASSWORD is required}"
