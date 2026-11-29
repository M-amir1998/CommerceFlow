# Builds the service jars on the host (tests skipped), then the six service images.
# Images are local only (commerceflow/<service>:local); nothing is pushed.
# Native tools (docker, mvnw) write progress to stderr; failures are detected via $LASTEXITCODE.
$ErrorActionPreference = 'Continue'
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root
if (-not $env:JAVA_HOME) {
  $jdk = Get-ChildItem -Directory (Join-Path $root '.local') -Filter 'jdk-21*' -ErrorAction SilentlyContinue | Select-Object -First 1
  if ($jdk) { $env:JAVA_HOME = $jdk.FullName }
}
& .\mvnw.cmd -q -DskipTests package
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
docker compose --profile demo build
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
docker image ls 'commerceflow/*' --format '{{.Repository}}:{{.Tag}}  {{.Size}}'
