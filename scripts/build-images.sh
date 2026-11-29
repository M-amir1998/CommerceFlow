#!/usr/bin/env bash
# Builds the service jars on the host (tests skipped), then the six service images.
# Images are local only (commerceflow/<service>:local); nothing is pushed.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
if [[ -z "${JAVA_HOME:-}" && -d .local ]]; then
  JAVA_HOME="$(find "$ROOT/.local" -maxdepth 1 -type d -name 'jdk-21*' | head -1)"
  export JAVA_HOME
fi
./mvnw -q -DskipTests package
docker compose --profile demo build
docker image ls 'commerceflow/*' --format '{{.Repository}}:{{.Tag}}  {{.Size}}'
