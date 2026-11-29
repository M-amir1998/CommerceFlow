#!/usr/bin/env bash
# Lints and renders the chart (defaults and every optional feature) and validates the output
# against the Kubernetes API schemas. Uses pinned container images; installs nothing.
# Validates manifests only: it does not prove that the services run on Kubernetes (see
# deployment/k8s-local for the actual local deployment).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
HELM="alpine/helm:3.19.0@sha256:aef9b56f64e866207d9591d0abd8f6d767b36aadd12edf68f8a719716d9d29c9"
KUBECONFORM="ghcr.io/yannh/kubeconform:v0.7.0@sha256:85dbef6b4b312b99133decc9c6fc9495e9fc5f92293d4ff3b7e1b30f5611823c"
K8S_VERSION="${K8S_VERSION:-1.31.0}"
OUT="$ROOT/target/helm"
mkdir -p "$OUT"
host() { if command -v cygpath >/dev/null; then cygpath -w "$1"; else echo "$1"; fi; }
export MSYS_NO_PATHCONV=1
docker run --rm -v "$(host "$ROOT/deployment/helm"):/charts:ro" "$HELM" lint --strict /charts/commerceflow
docker run --rm -v "$(host "$ROOT/deployment/helm"):/charts:ro" "$HELM" \
  template cf /charts/commerceflow --namespace commerceflow > "$OUT/default.yaml"
docker run --rm -v "$(host "$ROOT/deployment/helm"):/charts:ro" "$HELM" \
  template cf /charts/commerceflow --namespace commerceflow \
  -f /charts/ci/all-features-values.yaml > "$OUT/all-features.yaml"
for f in default all-features; do
  echo "== $f: $(grep -c '^kind:' "$OUT/$f.yaml") objects ($(grep '^kind:' "$OUT/$f.yaml" | sort | uniq -c | awk '{printf "%s %s, ", $1, $3}'))"
  docker run --rm -v "$(host "$OUT"):/m:ro" "$KUBECONFORM" -strict -summary \
    -kubernetes-version "$K8S_VERSION" "/m/$f.yaml"
done
