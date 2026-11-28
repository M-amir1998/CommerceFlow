# Shows disk usage of project-owned generated paths. Read-only.
$Root = Split-Path -Parent $PSScriptRoot
function Get-SizeMb($path) {
  $sum = (Get-ChildItem -Path $path -Recurse -File -Force -ErrorAction SilentlyContinue | Measure-Object -Property Length -Sum).Sum
  if ($null -eq $sum) { return 0 }
  return [math]::Round($sum / 1MB, 1)
}

Write-Output 'Project-owned paths (budget: build/cache 5 GB, local data/logs 3 GB)'
foreach ($p in '.local', 'results', 'data', 'target') {
  $full = Join-Path $Root $p
  if (Test-Path $full) { Write-Output ("  {0,-28} {1} MB" -f $p, (Get-SizeMb $full)) }
}
$targets = Get-ChildItem -Path (Join-Path $Root 'services') -Directory -Recurse -Depth 1 -Filter target -ErrorAction SilentlyContinue
$total = 0
foreach ($t in $targets) { $total += Get-SizeMb $t.FullName }
Write-Output ("  {0,-28} {1} MB" -f 'services/*/target', $total)

$drive = (Get-Item $Root).PSDrive
Write-Output ("Free disk: {0:N1} GiB" -f ($drive.Free / 1GB))
