# Starts (or updates) the full stack with the observability overlay: Prometheus, Grafana, Jaeger
# and trace export from every service.
# Stop with: docker compose -f compose.yaml -f compose.observe.yaml --profile demo down
# Native tools write progress to stderr; failures are detected via $LASTEXITCODE.
$ErrorActionPreference = 'Continue'
Set-Location (Split-Path -Parent $PSScriptRoot)
& "$PSScriptRoot\init-env.ps1" | Out-Null
docker compose -f compose.yaml -f compose.observe.yaml --profile demo up -d --wait --wait-timeout 300
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
Write-Output 'Grafana    http://127.0.0.1:3000  (anonymous viewer)'
Write-Output 'Prometheus http://127.0.0.1:9090'
Write-Output 'Jaeger     http://127.0.0.1:16686'
