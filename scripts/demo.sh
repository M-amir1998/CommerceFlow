#!/usr/bin/env bash
# One-command demo: starts the full stack (profile demo) if needed, then runs the scripted
# checkout through the gateway (scripts/demo/Demo.java). Tokens and secrets are never printed.
#
#   scripts/demo.sh            # start or reuse the stack, run the demo, leave it running
#   scripts/demo.sh --build    # rebuild jars and images first
#   scripts/demo.sh --down     # stop the stack afterwards (volumes are kept)
#   scripts/demo.sh --compensation   # capture is rejected: the saga compensates (order FAILED)
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
BUILD=false; DOWN=false; SCENARIO=()
for arg in "$@"; do
  case "$arg" in
    --build) BUILD=true ;;
    --down) DOWN=true ;;
    --compensation) SCENARIO=(compensation) ;;
    *) echo "Unknown option: $arg" >&2; exit 2 ;;
  esac
done
[[ -f .env ]] || scripts/init-env.sh
if [[ -z "${JAVA_HOME:-}" && -d .local ]]; then
  JAVA_HOME="$(find "$ROOT/.local" -maxdepth 1 -type d -name 'jdk-21*' | head -1)"
  export JAVA_HOME
fi
JAVA="${JAVA_HOME:+$JAVA_HOME/bin/}java"
$BUILD && scripts/build-images.sh
# --wait returns once every service is healthy (health checks, not sleeps); bounded by timeout.
docker compose --profile demo up -d --wait --wait-timeout 300
"$JAVA" scripts/demo/Demo.java "${SCENARIO[@]}"
if $DOWN; then docker compose --profile demo down; fi
