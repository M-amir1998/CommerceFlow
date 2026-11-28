#!/usr/bin/env bash
# Adds service databases and roles introduced by later milestones to an EXISTING PostgreSQL
# volume. The init script only runs automatically on an empty volume, so it is re-run here.
# Idempotent and non-destructive: nothing is dropped and existing passwords are not changed.
#
#   scripts/init-env.sh              # adds any new *_PASSWORD keys to .env
#   docker compose up -d --wait postgres   # recreates the container with the new environment
#   scripts/provision-databases.sh
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

# MSYS_NO_PATHCONV stops Git Bash on Windows from rewriting the container path; no-op elsewhere.
MSYS_NO_PATHCONV=1 docker compose exec -T postgres sh /docker-entrypoint-initdb.d/01-create-service-databases.sh
