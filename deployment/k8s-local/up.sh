#!/usr/bin/env bash
# Local Kubernetes smoke test: a kind cluster with the dev-only dependencies and the CommerceFlow
# chart, then the same demo as Compose (an order through the gateway with real Keycloak tokens).
#
#   deployment/k8s-local/up.sh       # create (or reuse) the cluster, deploy, run the demo
#   deployment/k8s-local/down.sh     # delete the cluster
#
# Opt-in and local only: refuses to run while the Compose stack is up (memory), never touches
# ~/.kube/config (the kubeconfig lives in target/k8s-local), and installs nothing system-wide (kind
# is downloaded to .local/bin with a checksum check). Needs about 5 GiB of Docker memory.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$ROOT"
CLUSTER=commerceflow
NS=commerceflow
KIND_VERSION=v0.33.0
# Kubernetes 1.34: from 1.35 on, the kubelet refuses cgroup v1 hosts by default (failCgroupV1), and
# Docker Desktop's WSL2 VM still runs cgroup v1 here (the 1.37 default image never started its
# control plane). Override with KIND_NODE_IMAGE on cgroup v2 hosts.
KIND_NODE_IMAGE="${KIND_NODE_IMAGE:-kindest/node:v1.34.11@sha256:44e222ee2132dab25ff87301682f89eb82c7880ea3a1bf543bfe9708fd08d67d}"
HELM="alpine/helm:3.19.0@sha256:aef9b56f64e866207d9591d0abd8f6d767b36aadd12edf68f8a719716d9d29c9"
WORK="$ROOT/target/k8s-local"
mkdir -p "$WORK" "$ROOT/.local/bin"
export KUBECONFIG="$WORK/kubeconfig"
# Git Bash must not rewrite container paths for docker; native tools (curl, kind, kubectl) need
# the normal path conversion, so the setting applies to docker calls only.
dk() { MSYS_NO_PATHCONV=1 docker "$@"; }
host() { if command -v cygpath >/dev/null; then cygpath -w "$1"; else echo "$1"; fi; }
log() { echo "[$(date -u +%H:%M:%S)] $*"; }

if docker ps --format '{{.Names}}' | grep -q '^commerceflow-'; then
  echo "The Compose stack is running; stop it first (docker compose --profile demo stop)." >&2
  exit 1
fi

# kind, pinned and verified.
case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) ASSET=kind-windows-amd64; KIND="$ROOT/.local/bin/kind.exe" ;;
  Darwin) ASSET=kind-darwin-$( [[ "$(uname -m)" == arm64 ]] && echo arm64 || echo amd64 ); KIND="$ROOT/.local/bin/kind" ;;
  *) ASSET=kind-linux-amd64; KIND="$ROOT/.local/bin/kind" ;;
esac
if [[ ! -x "$KIND" ]]; then
  base="https://github.com/kubernetes-sigs/kind/releases/download/$KIND_VERSION"
  curl -fsSL -o "$KIND.download" "$base/$ASSET"
  expected="$(curl -fsSL "$base/$ASSET.sha256sum" | awk '{print $1}')"
  actual="$(sha256sum "$KIND.download" | awk '{print $1}')"
  [[ "$expected" == "$actual" ]] || { echo "kind checksum mismatch" >&2; rm -f "$KIND.download"; exit 1; }
  mv "$KIND.download" "$KIND" && chmod +x "$KIND"
  log "kind $KIND_VERSION downloaded and verified"
fi

if ! "$KIND" get clusters 2>/dev/null | grep -qx "$CLUSTER"; then
  log "creating kind cluster $CLUSTER"
  "$KIND" create cluster --name "$CLUSTER" --image "$KIND_NODE_IMAGE" --kubeconfig "$KUBECONFIG" --wait 180s
fi
"$KIND" get kubeconfig --name "$CLUSTER" > "$KUBECONFIG"
"$KIND" get kubeconfig --name "$CLUSTER" --internal > "$WORK/kubeconfig-internal"

log "loading service images into the cluster"
for s in product-service inventory-service payment-service order-service notification-worker api-gateway; do
  "$KIND" load docker-image --name "$CLUSTER" "commerceflow/$s:local" >/dev/null
done

kubectl create namespace "$NS" --dry-run=client -o yaml | kubectl apply -f - >/dev/null
# Secret from the generated .env (only the keys the cluster needs); the temp file is removed.
keys="POSTGRES_ADMIN_PASSWORD CATALOG_DB_PASSWORD INVENTORY_DB_PASSWORD ORDERS_DB_PASSWORD PAYMENTS_DB_PASSWORD NOTIFICATIONS_DB_PASSWORD REDIS_PASSWORD KC_BOOTSTRAP_ADMIN_PASSWORD KC_CI_ADMIN_SECRET KC_CI_CUSTOMER_SECRET KC_DEMO_CUSTOMER_PASSWORD KC_DEMO_OPERATOR_PASSWORD"
umask 077
: > "$WORK/secrets.env"
for k in $keys; do grep "^$k=" .env >> "$WORK/secrets.env"; done
kubectl -n "$NS" create secret generic commerceflow-secrets --from-env-file="$WORK/secrets.env" \
  --dry-run=client -o yaml | kubectl apply -f - >/dev/null
rm -f "$WORK/secrets.env"

kubectl -n "$NS" create configmap postgres-init --from-file=deployment/compose/postgres/init/01-create-service-databases.sh \
  --dry-run=client -o yaml | kubectl apply -f - >/dev/null
kubectl -n "$NS" create configmap kafka-scripts --from-file=deployment/compose/kafka/create-topics.sh \
  --dry-run=client -o yaml | kubectl apply -f - >/dev/null
kubectl -n "$NS" create configmap keycloak-realm --from-file=deployment/keycloak/realm-commerceflow.json \
  --dry-run=client -o yaml | kubectl apply -f - >/dev/null

log "deploying dev-only dependencies"
kubectl -n "$NS" apply -f deployment/k8s-local/dependencies.yaml >/dev/null
kubectl -n "$NS" rollout status deployment/postgres --timeout=180s
kubectl -n "$NS" rollout status deployment/kafka --timeout=180s
kubectl -n "$NS" rollout status deployment/redis --timeout=120s
kubectl -n "$NS" wait --for=condition=complete job/kafka-init --timeout=180s
kubectl -n "$NS" rollout status deployment/keycloak --timeout=300s

log "installing the chart"
dk run --rm --network kind -v "$(host "$WORK/kubeconfig-internal"):/root/.kube/config:ro" \
  -v "$(host "$ROOT/deployment/helm"):/charts:ro" "$HELM" \
  upgrade --install cf /charts/commerceflow --namespace "$NS" --wait --timeout 10m
kubectl -n "$NS" get pods -o wide

log "port-forwarding the gateway, Keycloak and the admin APIs to the Compose ports"
pids=()
for pf in "svc/api-gateway 8080:8080" "svc/keycloak 8180:8080" "svc/product-service 8081:8081" \
          "svc/inventory-service 8083:8083" "svc/payment-service 8084:8084" "svc/notification-worker 8085:8085"; do
  # shellcheck disable=SC2086
  kubectl -n "$NS" port-forward $pf >/dev/null 2>&1 &
  pids+=($!)
done
trap 'kill "${pids[@]}" 2>/dev/null || true' EXIT
sleep 5
JAVA="${JAVA_HOME:+$JAVA_HOME/bin/}java"
if [[ -z "${JAVA_HOME:-}" && -d .local ]]; then
  JAVA="$(find "$ROOT/.local" -maxdepth 1 -type d -name 'jdk-21*' | head -1)/bin/java"
fi
"$JAVA" scripts/demo/Demo.java
kubectl -n "$NS" top pods 2>/dev/null || true
log "done; the cluster keeps running (deployment/k8s-local/down.sh deletes it)"
