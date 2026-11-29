#!/usr/bin/env bash
# Deletes the local kind cluster (and everything in it). Nothing else is touched.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
KIND="$ROOT/.local/bin/kind"; [[ -x "$KIND.exe" ]] && KIND="$KIND.exe"
"$KIND" delete cluster --name commerceflow --kubeconfig "$ROOT/target/k8s-local/kubeconfig"
