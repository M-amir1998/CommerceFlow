#!/usr/bin/env bash
# Starts (or updates) the full stack with the observability overlay: Prometheus, Grafana, Jaeger
# and trace export from every service. Stop with: docker compose -f compose.yaml -f compose.observe.yaml --profile demo down
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
[[ -f .env ]] || scripts/init-env.sh
scripts/init-env.sh >/dev/null   # adds GRAFANA_ADMIN_PASSWORD to an older .env
docker compose -f compose.yaml -f compose.observe.yaml --profile demo up -d --wait --wait-timeout 300
echo "Grafana    http://127.0.0.1:${GRAFANA_HOST_PORT:-3000}  (anonymous viewer)"
echo "Prometheus http://127.0.0.1:${PROMETHEUS_HOST_PORT:-9090}"
echo "Jaeger     http://127.0.0.1:${JAEGER_UI_HOST_PORT:-16686}"
