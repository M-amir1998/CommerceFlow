# One-command demo: starts the full stack (profile demo) if needed, then runs the scripted
# checkout through the gateway (scripts/demo/Demo.java). Tokens and secrets are never printed.
#
#   scripts\demo.ps1            # start or reuse the stack, run the demo, leave it running
#   scripts\demo.ps1 -Build     # rebuild jars and images first
#   scripts\demo.ps1 -Down      # stop the stack afterwards (volumes are kept)
#   scripts\demo.ps1 -Compensation   # capture is rejected: the saga compensates (order FAILED)
param([switch]$Build, [switch]$Down, [switch]$Compensation)
# Native tools (docker, mvnw) write progress to stderr; failures are detected via $LASTEXITCODE.
$ErrorActionPreference = 'Continue'
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

if (-not (Test-Path .env)) { & "$PSScriptRoot\init-env.ps1" }
if (-not $env:JAVA_HOME) {
  $jdk = Get-ChildItem -Directory (Join-Path $root '.local') -Filter 'jdk-21*' -ErrorAction SilentlyContinue | Select-Object -First 1
  if ($jdk) { $env:JAVA_HOME = $jdk.FullName }
}
$java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin\java.exe' } else { 'java' }

if ($Build) { & "$PSScriptRoot\build-images.ps1"; if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE } }
docker compose --profile demo up -d --wait --wait-timeout 300
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
if ($Compensation) { & $java scripts/demo/Demo.java compensation } else { & $java scripts/demo/Demo.java }
$code = $LASTEXITCODE
if ($Down) { docker compose --profile demo down }
exit $code
