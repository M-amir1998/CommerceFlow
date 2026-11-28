#!/bin/sh
# Runs once, on first start of an empty data volume (postgres image entrypoint).
# Creates one logical database per service, each owned by its own non-superuser login role.
# Services cannot read each other's databases: CONNECT is revoked from PUBLIC.
set -eu

create_service_db() {
  db="$1"
  role="$2"
  password="$3"
  # psql variables (:"x" identifier, :'x' literal) keep values out of the SQL text.
  psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname postgres \
    -v db="$db" -v role="$role" -v password="$password" <<'SQL'
CREATE ROLE :"role" LOGIN PASSWORD :'password' NOSUPERUSER NOCREATEDB NOCREATEROLE;
CREATE DATABASE :"db" OWNER :"role";
REVOKE ALL ON DATABASE :"db" FROM PUBLIC;
SQL
  echo "created database $db owned by $role"
}

create_service_db catalog catalog_app "${CATALOG_DB_PASSWORD:?CATALOG_DB_PASSWORD is required}"
