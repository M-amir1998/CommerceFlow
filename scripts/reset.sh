#!/usr/bin/env bash
# Stops the stack and deletes THIS project's Docker volumes (database, Kafka log).
# DRY RUN by default; pass --yes to delete. Only volumes labelled with the Compose project
# "commerceflow" are touched; other projects' volumes and all images are left alone.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
APPLY=false
for arg in "$@"; do
  case "$arg" in
    --yes) APPLY=true ;;
    *) echo "Unknown option: $arg" >&2; exit 2 ;;
  esac
done
mapfile -t volumes < <(docker volume ls -q --filter label=com.docker.compose.project=commerceflow)
echo "Containers: every service of the commerceflow Compose project (all profiles)"
if ((${#volumes[@]} == 0)); then echo "Volumes: none"; else printf 'Volume: %s\n' "${volumes[@]}"; fi
if ! $APPLY; then
  echo "Dry run only. Re-run with --yes to stop the stack and delete the volumes above."
  exit 0
fi
docker compose --profile '*' down --volumes --remove-orphans
echo "Stack stopped and project volumes removed. Run scripts/init-env.sh only if .env is gone."
