# Creates .env from .env.example with freshly generated random passwords.
# Refuses to overwrite an existing .env unless -Force is given. Values are never printed.
param([switch]$Force)
$ErrorActionPreference = 'Stop'
$Root = Split-Path -Parent $PSScriptRoot
$envFile = Join-Path $Root '.env'

if ((Test-Path $envFile) -and -not $Force) {
  Write-Output '.env already exists; leaving it unchanged (use -Force to regenerate).'
  return
}

function New-Secret {
  $bytes = New-Object byte[] 24
  [System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($bytes)
  return ([Convert]::ToBase64String($bytes)).Replace('+', '-').Replace('/', '_').TrimEnd('=')
}

$lines = Get-Content (Join-Path $Root '.env.example') | ForEach-Object {
  if ($_ -match '^([A-Z_]+_PASSWORD)=change-me') { "$($Matches[1])=$(New-Secret)" } else { $_ }
}
# UTF-8 without BOM, LF line endings, so Docker Compose and Bash read it identically.
[System.IO.File]::WriteAllText($envFile, (($lines -join "`n") + "`n"), (New-Object System.Text.UTF8Encoding $false))
Write-Output 'Wrote .env with generated local passwords (values not printed).'
