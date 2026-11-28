# Removes project-owned build output. DRY RUN by default; pass -Yes to delete.
# Only paths inside this repository are touched (never ~/.m2, Docker images or volumes).
param([switch]$Yes, [switch]$IncludeJdk)
$ErrorActionPreference = 'Stop'
$Root = (Resolve-Path (Split-Path -Parent $PSScriptRoot)).Path

$paths = @(Get-ChildItem -Path $Root -Directory -Recurse -Filter target -ErrorAction SilentlyContinue |
  Where-Object { $_.FullName -notlike "*\.git\*" } | ForEach-Object { $_.FullName })
foreach ($extra in 'results\tmp', '.local\downloads') {
  $full = Join-Path $Root $extra
  if (Test-Path $full) { $paths += $full }
}
if ($IncludeJdk) {
  $paths += @(Get-ChildItem -Path (Join-Path $Root '.local') -Directory -Filter 'jdk-*' -ErrorAction SilentlyContinue | ForEach-Object { $_.FullName })
}

if ($paths.Count -eq 0) { Write-Output 'Nothing to clean.'; return }
foreach ($p in $paths) {
  if (-not $p.StartsWith($Root + [IO.Path]::DirectorySeparatorChar)) { throw "Refusing to touch $p (outside repo)" }
  if ($Yes) { Remove-Item -Recurse -Force -Confirm:$false $p; Write-Output "removed $p" }
  else { Write-Output "would remove $p" }
}
if (-not $Yes) { Write-Output 'Dry run only. Re-run with -Yes to delete.' }
