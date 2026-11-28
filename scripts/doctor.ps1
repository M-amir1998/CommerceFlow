# Read-only environment check for Windows PowerShell. Reports; changes nothing.
$Root = Split-Path -Parent $PSScriptRoot
function Ok($m) { Write-Output "  [ok]   $m" }
function Warn($m) { Write-Output "  [warn] $m" }
function Miss($m) { Write-Output "  [miss] $m" }

Write-Output "CommerceFlow doctor ($((Get-Date).ToUniversalTime().ToString('s'))Z)"

Write-Output 'Java'
$java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin\java.exe' } else { 'java' }
try {
  $ver = (& cmd /c "`"$java`" -version 2>&1" | Select-Object -First 1)
  if ($LASTEXITCODE -eq 0) { Ok $ver } else { Miss 'no java (set JAVA_HOME or run scripts\bootstrap-jdk.ps1)' }
} catch { Miss 'no java (set JAVA_HOME or run scripts\bootstrap-jdk.ps1)' }
$localJdk = Get-ChildItem -Path (Join-Path $Root '.local') -Directory -Filter 'jdk-21*' -ErrorAction SilentlyContinue | Select-Object -Last 1
if ($localJdk) { Ok "project-local JDK: $($localJdk.FullName)" }

Write-Output 'Build'
if (Test-Path (Join-Path $Root 'mvnw.cmd')) { Ok 'Maven Wrapper present' } else { Miss 'mvnw.cmd missing' }

Write-Output 'Git / GitHub'
if (Get-Command git -ErrorAction SilentlyContinue) { Ok (git --version) } else { Miss 'git' }
if (Get-Command gh -ErrorAction SilentlyContinue) { Ok ((gh --version) | Select-Object -First 1) } else { Warn 'gh not installed' }

Write-Output 'Containers'
if (Get-Command docker -ErrorAction SilentlyContinue) {
  docker info *> $null
  if ($LASTEXITCODE -eq 0) { Ok "Docker daemon reachable ($(docker version --format '{{.Server.Version}}'))" }
  else { Warn 'docker CLI found but daemon not reachable: integration tests will be BLOCKED' }
} else { Warn 'docker not installed' }

Write-Output 'Resources'
$os = Get-CimInstance Win32_OperatingSystem
Ok ("CPUs: {0}" -f [Environment]::ProcessorCount)
Ok ("RAM total {0:N1} GiB, free {1:N1} GiB" -f ($os.TotalVisibleMemorySize / 1MB), ($os.FreePhysicalMemory / 1MB))
$drive = (Get-Item $Root).PSDrive
$freeGb = [math]::Floor($drive.Free / 1GB)
if ($freeGb -lt 30) { Warn "free disk $freeGb GiB (< 30 GiB reserve)" } else { Ok "free disk $freeGb GiB" }
