#!/usr/bin/env bash
# Shows disk usage of project-owned generated paths and project-labelled Docker resources.
# Read-only.
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT" || exit 1

echo "Project-owned paths (budget: build/cache 5 GB, local data/logs 3 GB)"
for p in .local results data; do
  [[ -e "$p" ]] && printf '  %-28s %s\n' "$p" "$(du -sh "$p" 2>/dev/null | cut -f1)"
done
targets=$(find services contracts integration-tests load-tests -maxdepth 2 -type d -name target 2>/dev/null)
if [[ -n "$targets" ]]; then
  # shellcheck disable=SC2086
  printf '  %-28s %s\n' "*/target (all modules)" "$(du -shc $targets 2>/dev/null | tail -1 | cut -f1)"
fi
[[ -d target ]] && printf '  %-28s %s\n' "target (root)" "$(du -sh target | cut -f1)"

echo "Maven local repository (shared, not deleted by project scripts)"
[[ -d "$HOME/.m2/repository" ]] && printf '  %-28s %s\n' "~/.m2/repository" "$(du -sh "$HOME/.m2/repository" 2>/dev/null | cut -f1)"

if docker info >/dev/null 2>&1; then
  echo "Docker resources labelled com.docker.compose.project=commerceflow"
  docker volume ls --filter label=com.docker.compose.project=commerceflow --format '  volume {{.Name}}'
  docker image ls --filter reference='commerceflow/*' --format '  image  {{.Repository}}:{{.Tag}} {{.Size}}'
else
  echo "Docker daemon not reachable; skipping Docker resources"
fi

echo "Free disk: $(df -Ph "$ROOT" | awk 'NR==2 {print $4}')"
