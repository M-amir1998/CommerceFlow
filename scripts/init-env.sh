#!/usr/bin/env bash
# Creates .env from .env.example with freshly generated random passwords.
# Refuses to overwrite an existing .env (pass --force to replace it).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

if [[ -f .env && "${1:-}" != "--force" ]]; then
  echo ".env already exists; leaving it unchanged (use --force to regenerate)."
  exit 0
fi

random_secret() {
  # 24 random bytes as URL-safe base64 without padding: 32 characters.
  head -c 24 /dev/urandom | base64 | tr '+/' '-_' | tr -d '=\n'
}

tmp="$(mktemp)"
while IFS= read -r line; do
  if [[ "$line" =~ ^([A-Z_]+_PASSWORD)=change-me ]]; then
    echo "${BASH_REMATCH[1]}=$(random_secret)"
  else
    echo "$line"
  fi
done < .env.example > "$tmp"
mv "$tmp" .env
chmod 600 .env 2>/dev/null || true
echo "Wrote .env with generated local passwords (values not printed)."
