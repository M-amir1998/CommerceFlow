#!/usr/bin/env bash
# Read-only environment check. Reports what is available; changes nothing.
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ok() { printf '  [ok]   %s\n' "$*"; }
warn() { printf '  [warn] %s\n' "$*"; }
miss() { printf '  [miss] %s\n' "$*"; }

echo "CommerceFlow doctor ($(date -u +%Y-%m-%dT%H:%M:%SZ))"

echo "Java"
JAVA="${JAVA_HOME:+$JAVA_HOME/bin/}java"
if "$JAVA" -version >/dev/null 2>&1; then
  ver="$("$JAVA" -version 2>&1 | head -1)"
  ok "$ver"
  [[ "$ver" =~ \"(2[1-9]|[3-9][0-9]) ]] || warn "Java 21+ required"
else
  miss "no java (set JAVA_HOME or run scripts/bootstrap-jdk.sh)"
fi
ls -d "$ROOT"/.local/jdk-21* >/dev/null 2>&1 && ok "project-local JDK: $(ls -d "$ROOT"/.local/jdk-21* | tail -1)"

echo "Build"
[[ -x "$ROOT/mvnw" ]] && ok "Maven Wrapper present" || miss "mvnw missing or not executable"

echo "Git / GitHub"
command -v git >/dev/null && ok "$(git --version)" || miss "git"
command -v gh >/dev/null && ok "$(gh --version | head -1)" || warn "gh not installed (only needed for publishing)"

echo "Containers"
if command -v docker >/dev/null; then
  if docker info >/dev/null 2>&1; then
    ok "Docker daemon reachable ($(docker version --format '{{.Server.Version}}' 2>/dev/null))"
  else
    warn "docker CLI found but daemon not reachable: integration tests will be BLOCKED"
  fi
  docker compose version >/dev/null 2>&1 && ok "$(docker compose version)" || warn "docker compose missing"
else
  warn "docker not installed: integration tests and local stack unavailable"
fi

echo "Resources"
command -v nproc >/dev/null && ok "CPUs: $(nproc)"
if [[ -r /proc/meminfo ]]; then
  # Git Bash on Windows exposes MemFree but not MemAvailable; fall back to MemFree.
  awk '/MemTotal/ {t=$2} /MemFree/ {f=$2} /MemAvailable/ {a=$2} END {if (a == "") a = f; printf "  [ok]   RAM total %.1f GiB, available %.1f GiB\n", t/1048576, a/1048576}' /proc/meminfo
fi
free_kb="$(df -Pk "$ROOT" | awk 'NR==2 {print $4}')"
free_gb=$((free_kb / 1048576))
if ((free_gb < 30)); then warn "free disk ${free_gb} GiB (< 30 GiB reserve)"; else ok "free disk ${free_gb} GiB"; fi
