<#
.SYNOPSIS
  Runs the project checks: Groovy unit tests, then the Bruno API tests against the tenant.

.DESCRIPTION
  Runs in PowerShell 7 on Windows, macOS and Linux. scripts/test.sh does the same
  for macOS and Linux without PowerShell.

.EXAMPLE
  ./scripts/test.ps1                 # unit tests + read-only API tests
  ./scripts/test.ps1 -Unit           # unit tests only (no tenant needed)
  ./scripts/test.ps1 -Write          # also run the create and change tests (writes ZTEST suppliers to S/4)
  ./scripts/test.ps1 -Folder supplier-api/examples   # create examples (writes 5 ZTEST suppliers to S/4)
#>
param(
    [switch]$Unit,
    [switch]$Write,
    [string]$Folder = 'supplier-api/read',
    [string]$Environment = 'integration-suite'
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot

Write-Host '== Groovy unit tests ==' -ForegroundColor Cyan
Push-Location (Join-Path $root 'tests/groovy')
try {
    if ($env:OS -eq 'Windows_NT') { & ./gradlew.bat test --console=plain } else { & sh ./gradlew test --console=plain }
    if ($LASTEXITCODE) { exit $LASTEXITCODE }
} finally { Pop-Location }
if ($Unit) { exit 0 }

$envFile = Join-Path $root "bruno-api-tests/environments/$Environment.bru"
if (-not (Test-Path $envFile)) {
    Write-Host "Missing $envFile - copy integration-suite.bru.sample and fill in tenant URL and credentials." -ForegroundColor Yellow
    exit 2
}

Push-Location (Join-Path $root 'bruno-api-tests')
try {
    Write-Host "== Bruno: $Folder ==" -ForegroundColor Cyan
    & bru run $Folder -r --env $Environment
    $code = $LASTEXITCODE
    if (-not $code -and $Write) {
        Write-Host '== Bruno: supplier-api/write (creates and changes test suppliers) ==' -ForegroundColor Cyan
        & bru run supplier-api/write -r --env $Environment
        $code = $LASTEXITCODE
    }
    exit $code
} finally { Pop-Location }
