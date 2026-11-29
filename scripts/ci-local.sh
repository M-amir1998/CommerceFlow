#!/usr/bin/env bash
# Runs the Jenkinsfile's default gates locally (there is no Jenkins controller for this project
# yet), in the same order, and prints one line per gate: PASS, FAIL or SKIPPED.
#
#   scripts/ci-local.sh              # all default gates (Docker required for most)
#   scripts/ci-local.sh --quick      # no integration, end-to-end, scans or images
#
# Scanner images are the pinned ones from the Jenkinsfile. Reports go to target/security, the SBOM
# to target/bom.json. The script stops at the first failing gate, like the pipeline.
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
QUICK=false; [[ "${1:-}" == "--quick" ]] && QUICK=true
GITLEAKS_IMAGE="$(sed -nE "s/.*GITLEAKS_IMAGE = '([^']+)'.*/\1/p" Jenkinsfile)"
TRIVY_IMAGE="$(sed -nE "s/.*TRIVY_IMAGE = '([^']+)'.*/\1/p" Jenkinsfile)"
TRIVY_CACHE="${TRIVY_CACHE:-$HOME/.cache/trivy}"
if [[ -z "${JAVA_HOME:-}" && -d .local ]]; then
  JAVA_HOME="$(find "$ROOT/.local" -maxdepth 1 -type d -name 'jdk-21*' | head -1)"; export JAVA_HOME
fi
# Git Bash must not rewrite container paths for docker, but the Maven wrapper needs path
# conversion, so the setting applies to docker calls only.
dk() { MSYS_NO_PATHCONV=1 docker "$@"; }
host() { if command -v cygpath >/dev/null; then cygpath -w "$1"; else echo "$1"; fi; }
mkdir -p target/security "$TRIVY_CACHE"
SUMMARY=()
gate() {
  local name="$1"; shift
  local start=$SECONDS
  echo "== $name"
  if "$@"; then
    SUMMARY+=("PASS     $name ($((SECONDS - start)) s)")
  else
    SUMMARY+=("FAIL     $name ($((SECONDS - start)) s)")
    printf '%s\n' "${SUMMARY[@]}"
    exit 1
  fi
}
skip() { SUMMARY+=("SKIPPED  $1 ($2)"); }

gate "Toolchain and dependency manifest" sh -c './mvnw -B -ntp -q validate && ./mvnw -B -ntp -q dependency:list -DoutputFile=target/dependencies.txt -DappendOutput=false'
gate "Secret scan (history)" dk run --rm -v "$(host "$ROOT"):/repo:ro" -v "$(host "$ROOT/target/security"):/out" \
  "$GITLEAKS_IMAGE" git /repo --redact --no-banner --report-format json --report-path /out/gitleaks.json
gate "Format" ./mvnw -B -ntp -q spotless:check
gate "Unit, contract and architecture tests, SpotBugs, package" ./mvnw -B -ntp verify -q
gate "SBOM (CycloneDX)" ./mvnw -B -ntp -q cyclonedx:makeAggregateBom
if $QUICK; then
  skip "Integration tests" "--quick"; skip "End-to-end smoke" "--quick"
  skip "Dependency scan" "--quick"; skip "Images and image scan" "--quick"
else
  gate "Integration tests" ./mvnw -B -ntp -q -Pintegration verify -pl '!integration-tests'
  gate "End-to-end smoke (authenticated)" ./mvnw -B -ntp -q -Pintegration -pl integration-tests verify \
    -Dit.test=CheckoutEndToEndIT,KeycloakRealmIT
  gate "Dependency scan (jars, HIGH/CRITICAL reported, CRITICAL fixable fails)" sh -c "
    MSYS_NO_PATHCONV=1 docker run --rm -v '$(host "$ROOT"):/src:ro' -v '$(host "$ROOT/target/security"):/out' -v '$(host "$TRIVY_CACHE"):/root/.cache/trivy' $TRIVY_IMAGE \
      rootfs --scanners vuln --severity HIGH,CRITICAL --ignore-unfixed --ignorefile /src/.trivyignore --format json --output /out/trivy-jars.json /src/services &&
    MSYS_NO_PATHCONV=1 docker run --rm -v '$(host "$ROOT"):/src:ro' -v '$(host "$TRIVY_CACHE"):/root/.cache/trivy' $TRIVY_IMAGE \
      rootfs --scanners vuln --severity CRITICAL --ignore-unfixed --ignorefile /src/.trivyignore --exit-code 1 --quiet /src/services"
  gate "Images" sh -c "./mvnw -B -ntp -q -DskipTests package && docker compose --profile demo build"
  for s in product-service inventory-service payment-service order-service notification-worker api-gateway; do
    gate "Image scan $s" sh -c "
      MSYS_NO_PATHCONV=1 docker run --rm -v /var/run/docker.sock:/var/run/docker.sock:ro -v '$(host "$ROOT"):/src:ro' -v '$(host "$ROOT/target/security"):/out' \
        -v '$(host "$TRIVY_CACHE"):/root/.cache/trivy' $TRIVY_IMAGE image --scanners vuln --severity HIGH,CRITICAL --ignore-unfixed \
        --ignorefile /src/.trivyignore --format json --output /out/trivy-image-$s.json commerceflow/$s:local &&
      MSYS_NO_PATHCONV=1 docker run --rm -v /var/run/docker.sock:/var/run/docker.sock:ro -v '$(host "$ROOT"):/src:ro' -v '$(host "$TRIVY_CACHE"):/root/.cache/trivy' \
        $TRIVY_IMAGE image --scanners vuln --severity CRITICAL --ignore-unfixed --ignorefile /src/.trivyignore --exit-code 1 --quiet commerceflow/$s:local"
  done
fi
gate "Helm lint, template and schema" deployment/helm/validate.sh
echo
printf '%s\n' "${SUMMARY[@]}"
