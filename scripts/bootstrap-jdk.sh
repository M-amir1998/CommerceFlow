#!/usr/bin/env bash
# Downloads a portable Eclipse Temurin 21 JDK into the git-ignored .local/ directory and
# verifies its SHA-256 checksum. No admin rights, PATH or registry changes are involved.
# Afterwards:  export JAVA_HOME="$(scripts/bootstrap-jdk.sh --print-home)"
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
LOCAL="$ROOT/.local"
FEATURE=21

case "$(uname -s)" in
  Linux*) OS=linux; EXT=tar.gz ;;
  Darwin*) OS=mac; EXT=tar.gz ;;
  MINGW* | MSYS* | CYGWIN*) OS=windows; EXT=zip ;;
  *) echo "Unsupported OS: $(uname -s)" >&2; exit 1 ;;
esac
case "$(uname -m)" in
  x86_64 | amd64) ARCH=x64 ;;
  aarch64 | arm64) ARCH=aarch64 ;;
  *) echo "Unsupported architecture: $(uname -m)" >&2; exit 1 ;;
esac

existing() { find "$LOCAL" -maxdepth 1 -type d -name "jdk-${FEATURE}*" 2>/dev/null | sort | tail -1; }

if [[ "${1:-}" == "--print-home" ]]; then
  home="$(existing)"
  [[ -n "$home" ]] || { echo "No JDK in $LOCAL; run scripts/bootstrap-jdk.sh first" >&2; exit 1; }
  [[ "$OS" == mac ]] && home="$home/Contents/Home"
  echo "$home"
  exit 0
fi

if [[ -n "$(existing)" ]]; then
  echo "JDK already present: $(existing)"
  exit 0
fi

mkdir -p "$LOCAL/downloads"
API="https://api.adoptium.net/v3/assets/latest/${FEATURE}/hotspot?architecture=${ARCH}&image_type=jdk&os=${OS}&vendor=eclipse"
META="$(curl -fsS "$API")"
LINK="$(printf '%s' "$META" | grep -o '"link": *"[^"]*\.'"$EXT"'"' | head -1 | sed 's/.*"\(http[^"]*\)"/\1/')"
SUM="$(printf '%s' "$META" | grep -o '"checksum": *"[0-9a-f]\{64\}"' | tail -1 | grep -o '[0-9a-f]\{64\}')"
[[ -n "$LINK" && -n "$SUM" ]] || { echo "Could not parse Adoptium API response" >&2; exit 1; }

ARCHIVE="$LOCAL/downloads/temurin-${FEATURE}.${EXT}"
echo "Downloading $LINK"
curl -fsSL -o "$ARCHIVE" "$LINK"
echo "$SUM  $ARCHIVE" | sha256sum -c -
if [[ "$EXT" == zip ]]; then unzip -q "$ARCHIVE" -d "$LOCAL"; else tar -xzf "$ARCHIVE" -C "$LOCAL"; fi
rm -f "$ARCHIVE"
echo "Installed: $(existing)"
