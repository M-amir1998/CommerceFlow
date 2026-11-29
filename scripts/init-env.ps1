# Creates .env from .env.example, generating a random value for every *_PASSWORD and *_SECRET
# placeholder.
# If .env already exists, keys missing from it (added by newer milestones) are appended;
# existing values are never changed. Generated values are never printed.
$ErrorActionPreference = 'Stop'
$Root = Split-Path -Parent $PSScriptRoot
$envFile = Join-Path $Root '.env'
$utf8NoBom = New-Object System.Text.UTF8Encoding $false

function New-Secret {
  $bytes = New-Object byte[] 24
  [System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($bytes)
  return ([Convert]::ToBase64String($bytes)).Replace('+', '-').Replace('/', '_').TrimEnd('=')
}

function Format-Line($line) {
  if ($line -match '^([A-Z_]+_(PASSWORD|SECRET))=change-me') { return "$($Matches[1])=$(New-Secret)" }
  return $line
}

$example = Get-Content (Join-Path $Root '.env.example')

if (-not (Test-Path $envFile)) {
  $lines = $example | ForEach-Object { Format-Line $_ }
  # UTF-8 without BOM, LF line endings, so Docker Compose and Bash read it identically.
  [System.IO.File]::WriteAllText($envFile, (($lines -join "`n") + "`n"), $utf8NoBom)
  Write-Output 'Wrote .env with generated local passwords.'
  return
}

$existing = Get-Content $envFile
$added = 0
foreach ($line in $example) {
  if ($line -match '^([A-Z_]+)=') {
    $key = $Matches[1]
    if (-not ($existing | Where-Object { $_ -like "$key=*" })) {
      [System.IO.File]::AppendAllText($envFile, (Format-Line $line) + "`n", $utf8NoBom)
      Write-Output "added $key"
      $added++
    }
  }
}
Write-Output ".env exists; $added missing key(s) appended, existing values unchanged."
