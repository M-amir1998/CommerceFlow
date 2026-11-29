# Stops the stack and deletes THIS project's Docker volumes (database, Kafka log).
# DRY RUN by default; pass -Yes to delete. Only volumes labelled with the Compose project
# "commerceflow" are touched; other projects' volumes and all images are left alone.
param([switch]$Yes)
# Native tools (docker, mvnw) write progress to stderr; failures are detected via $LASTEXITCODE.
$ErrorActionPreference = 'Continue'
Set-Location (Split-Path -Parent $PSScriptRoot)
$volumes = @(docker volume ls -q --filter label=com.docker.compose.project=commerceflow)
Write-Output 'Containers: every service of the commerceflow Compose project (all profiles)'
if ($volumes.Count -eq 0) { Write-Output 'Volumes: none' } else { $volumes | ForEach-Object { Write-Output "Volume: $_" } }
if (-not $Yes) {
  Write-Output 'Dry run only. Re-run with -Yes to stop the stack and delete the volumes above.'
  exit 0
}
docker compose --profile '*' down --volumes --remove-orphans
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
Write-Output 'Stack stopped and project volumes removed. Run scripts\init-env.ps1 only if .env is gone.'
