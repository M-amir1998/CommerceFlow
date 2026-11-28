# Downloads a portable Eclipse Temurin 21 JDK (Windows x64) into the git-ignored .local\
# directory and verifies its SHA-256 checksum. No admin rights, PATH or registry changes.
# Afterwards, for the current PowerShell session only:
#   $env:JAVA_HOME = (& .\scripts\bootstrap-jdk.ps1 -PrintHome)
param([switch]$PrintHome)
$ErrorActionPreference = 'Stop'

$Root = Split-Path -Parent $PSScriptRoot
$Local = Join-Path $Root '.local'

function Get-ExistingJdk {
  Get-ChildItem -Path $Local -Directory -Filter 'jdk-21*' -ErrorAction SilentlyContinue |
    Sort-Object Name | Select-Object -Last 1
}

if ($PrintHome) {
  $jdk = Get-ExistingJdk
  if ($null -eq $jdk) { throw "No JDK in $Local; run scripts\bootstrap-jdk.ps1 first" }
  return $jdk.FullName
}

$existing = Get-ExistingJdk
if ($null -ne $existing) { Write-Output "JDK already present: $($existing.FullName)"; return }

New-Item -ItemType Directory -Force (Join-Path $Local 'downloads') | Out-Null
$api = 'https://api.adoptium.net/v3/assets/latest/21/hotspot?architecture=x64&image_type=jdk&os=windows&vendor=eclipse'
$asset = (Invoke-RestMethod -Uri $api)[0].binary.package
$archive = Join-Path $Local 'downloads\temurin-21.zip'

Write-Output "Downloading $($asset.link)"
Invoke-WebRequest -Uri $asset.link -OutFile $archive -UseBasicParsing
$actual = (Get-FileHash -Algorithm SHA256 $archive).Hash.ToLowerInvariant()
if ($actual -ne $asset.checksum) {
  Remove-Item $archive
  throw "Checksum mismatch: expected $($asset.checksum), got $actual"
}
Expand-Archive -Path $archive -DestinationPath $Local
Remove-Item $archive
Write-Output "Installed: $((Get-ExistingJdk).FullName)"
