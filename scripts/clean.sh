#!/usr/bin/env bash
# Removes project-owned build output. DRY RUN by default; pass --yes to delete.
# Scope is limited to paths inside this repository. It never touches ~/.m2, Docker images,
# Docker volumes or anything outside the repo. The portable JDK in .local/ is kept unless
# --include-jdk is given.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

APPLY=false
INCLUDE_JDK=false
for arg in "$@"; do
  case "$arg" in
    --yes) APPLY=true ;;
    --include-jdk) INCLUDE_JDK=true ;;
    *) echo "Unknown option: $arg" >&2; exit 2 ;;
  esac
done

mapfile -t paths < <(find . -path ./.git -prune -o -type d -name target -print 2>/dev/null)
[[ -d results/tmp ]] && paths+=("./results/tmp")
[[ -d .local/downloads ]] && paths+=("./.local/downloads")
if $INCLUDE_JDK; then
  while IFS= read -r d; do paths+=("$d"); done < <(find ./.local -maxdepth 1 -type d -name 'jdk-*' 2>/dev/null)
fi

if ((${#paths[@]} == 0)); then echo "Nothing to clean."; exit 0; fi
for p in "${paths[@]}"; do
  # Safety: every path must resolve inside the repository.
  real="$(cd "$p" && pwd)"
  [[ "$real" == "$ROOT"/* ]] || { echo "Refusing to touch $real (outside repo)" >&2; exit 1; }
  if $APPLY; then rm -rf -- "$real" && echo "removed $p"; else echo "would remove $p ($(du -sh "$p" | cut -f1))"; fi
done
$APPLY || echo "Dry run only. Re-run with --yes to delete."
