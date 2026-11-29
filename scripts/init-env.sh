#!/usr/bin/env bash
# Creates .env from .env.example, generating a random value for every *_PASSWORD and *_SECRET
# placeholder.
# If .env already exists, keys that are missing from it (added by newer milestones) are appended;
# existing values are never changed. Generated values are never printed.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

random_secret() {
  # 24 random bytes as URL-safe base64 without padding: 32 characters.
  head -c 24 /dev/urandom | base64 | tr '+/' '-_' | tr -d '=\n'
}

render() {
  # Prints an .env.example line with its password placeholder replaced by a random secret.
  local line="$1"
  if [[ "$line" =~ ^([A-Z_]+_(PASSWORD|SECRET))=change-me ]]; then
    echo "${BASH_REMATCH[1]}=$(random_secret)"
  else
    echo "$line"
  fi
}

if [[ ! -f .env ]]; then
  tmp="$(mktemp)"
  while IFS= read -r line; do render "$line"; done < .env.example > "$tmp"
  mv "$tmp" .env
  chmod 600 .env 2>/dev/null || true
  echo "Wrote .env with generated local passwords."
  exit 0
fi

added=0
while IFS= read -r line; do
  [[ "$line" =~ ^([A-Z_]+)= ]] || continue
  key="${BASH_REMATCH[1]}"
  if ! grep -q "^${key}=" .env; then
    render "$line" >> .env
    echo "added $key"
    added=$((added + 1))
  fi
done < .env.example
echo ".env exists; $added missing key(s) appended, existing values unchanged."
