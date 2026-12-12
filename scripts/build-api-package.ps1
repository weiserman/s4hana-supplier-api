<#
.SYNOPSIS
  Builds the package that is handed to partners who integrate with the Supplier API.

.DESCRIPTION
  Output (dist/supplier-api, plus a zip next to it):
    supplier-api.openapi.yaml   the contract as ONE self-contained OpenAPI 3.0 file
    README.md                   docs/api-guide.md without its internal blocks
    examples/                   request and answer examples, one answer per error code
    index.html                  with -Html: the contract as a reference page to read in a browser

  The contract in api/openapi refers to the example files (one source for contract,
  tests and docs). Standard OpenAPI tools do not follow such references inside
  examples, so the package gets a copy with every example written into the file.

  Runs in PowerShell 7 on Windows, macOS and Linux. scripts/build-api-package.sh does
  the same for macOS and Linux without PowerShell; keep the two in step (the same
  input must give the same files).

  Needs nothing but PowerShell. -Html also needs Node.js and access to npm: it runs
  the Redocly CLI, which first lints the packaged contract (the build stops on errors)
  and then renders the page. See docs/sharing-the-api.md.

.EXAMPLE
  ./scripts/build-api-package.ps1
  ./scripts/build-api-package.ps1 -Html -ServerUrl https://api.example.com/supplier-api/v1 -ContactName 'Supplier API team' -ContactEmail api@example.com
#>
param(
    # Base address partners call, e.g. the API Management proxy. Default: the placeholder of the contract.
    [string]$ServerUrl,
    # OAuth token address for partners. Default: the placeholder of the contract.
    [string]$TokenUrl,
    # Support contact shown in the contract.
    [string]$ContactName,
    [string]$ContactEmail,
    [string]$OutDir,
    # Lint the packaged contract and add index.html (Redocly CLI through npx).
    [switch]$Html,
    [string]$RedoclyVersion = 'latest'
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
if (-not $OutDir) { $OutDir = Join-Path $root 'dist/supplier-api' }
$utf8 = New-Object System.Text.UTF8Encoding($false)

function Read-Text([string]$path) { ([System.IO.File]::ReadAllText($path, $utf8)) -replace "`r`n", "`n" }
function Write-Text([string]$path, [string]$text) { [System.IO.File]::WriteAllText($path, $text, $utf8) }
function Assert-Contains([string]$text, [string]$needle, [string]$what) {
    if (-not $text.Contains($needle)) { throw "$what`: expected to find '$needle'. The source changed; adjust build-api-package.ps1." }
}

if ($ServerUrl) {
    if ($ServerUrl -notmatch '^https://[^\s/]+(/[^\s]*)?$' -or $ServerUrl.EndsWith('/')) { throw "-ServerUrl must be an https address without a trailing slash." }
}
if ($TokenUrl -and $TokenUrl -notmatch '^https://\S+$') { throw "-TokenUrl must be an https address." }

# ---------------------------------------------------------------- contract
$contractPath = Join-Path $root 'api/openapi/supplier-api.yaml'
$contractDir = Split-Path -Parent $contractPath
$spec = Read-Text $contractPath
if ($spec -notmatch '(?m)^  version:\s*(\S+)\s*$') { throw 'No info.version in the contract.' }
$version = $Matches[1]

# Write every referenced example into the file. JSON is valid YAML, so the example is
# placed as it is, indented below its key.
$inlined = 0
$spec = [regex]::Replace($spec, "(?m)^(?<indent> *)(?<key>example|value): \{ \`$ref: '(?<path>\.\./examples/[^']+)' \}[ \t]*`$", {
    param($m)
    $file = Join-Path $contractDir $m.Groups['path'].Value
    $json = (Read-Text $file).Trim()
    $null = $json | ConvertFrom-Json   # fails on a broken example
    $pad = $m.Groups['indent'].Value + '  '
    $lines = $json -split "`n" | ForEach-Object { $pad + $_.TrimEnd() }
    $script:inlined++
    $m.Groups['indent'].Value + $m.Groups['key'].Value + ":`n" + ($lines -join "`n")
})
if ($spec -match "\`$ref:\s*'(?!#/)") { throw "A reference to another file is left in the contract: $($Matches[0]). Only '{ `$ref: '../examples/...' }' on an example or value line is handled." }

if ($ServerUrl) {
    $before = $spec
    $spec = [regex]::Replace($spec, '(?ms)^servers:\n.*?(?=^security:)', "servers:`n  - url: $ServerUrl`n")
    if ($spec -eq $before) { throw 'Could not find the servers block of the contract.' }
}
if ($TokenUrl) {
    $before = $spec
    $spec = [regex]::Replace($spec, '(?m)^(\s*tokenUrl:).*$', "`$1 $TokenUrl")
    if ($spec -eq $before) { throw 'Could not find tokenUrl in the contract.' }
}
if ($ContactName -or $ContactEmail) {
    $contact = "  contact:`n"
    if ($ContactName) { $contact += "    name: '" + $ContactName.Replace("'", "''") + "'`n" }
    if ($ContactEmail) { $contact += "    email: '" + $ContactEmail.Replace("'", "''") + "'`n" }
    $spec = [regex]::Replace($spec, '(?m)^(  version:.*\n)', "`$1$contact")
}

# ---------------------------------------------------------------- guide -> README
$guide = Read-Text (Join-Path $root 'docs/api-guide.md')
$guide = [regex]::Replace($guide, '(?s)<!-- internal:start -->.*?<!-- internal:end -->\n?', '')
foreach ($pair in @(
        @('(../api/openapi/supplier-api.yaml)', '(supplier-api.openapi.yaml)'),
        @('(../api/examples/errors)', '(examples/errors)'),
        @('(../api/examples)', '(examples)'))) {
    Assert-Contains $guide $pair[0] 'docs/api-guide.md'
    $guide = $guide.Replace($pair[0], $pair[1])
}
if ($ServerUrl) {
    Assert-Contains $guide 'https://<tenant>/http/supplier-api/v1' 'docs/api-guide.md'
    $guide = $guide.Replace('https://<tenant>/http/supplier-api/v1', $ServerUrl)
}
if ($guide -match '\]\((?!https?://|#|examples|supplier-api\.openapi\.yaml)[^)]*\)') { throw "The guide links to something that is not in the package: $($Matches[0]). Put it in an internal block." }
if ($guide -match 'internal:') { throw 'Unbalanced internal block markers in docs/api-guide.md.' }

# ---------------------------------------------------------------- write
if (Test-Path $OutDir) { Remove-Item -Recurse -Force $OutDir }
$null = New-Item -ItemType Directory -Force (Join-Path $OutDir 'examples/errors')
Write-Text (Join-Path $OutDir 'supplier-api.openapi.yaml') $spec
Write-Text (Join-Path $OutDir 'README.md') $guide
$examples = Join-Path $root 'api/examples'
Get-ChildItem $examples -Filter *.json | Copy-Item -Destination (Join-Path $OutDir 'examples')
Get-ChildItem (Join-Path $examples 'errors') -Filter *.json | Copy-Item -Destination (Join-Path $OutDir 'examples/errors')

if ($Html) {
    $specFile = Join-Path $OutDir 'supplier-api.openapi.yaml'
    $redocly = "@redocly/cli@$RedoclyVersion"   # in a variable: a bare @name is splatting in PowerShell
    $npx = if ($IsWindows) { 'npx.cmd' } else { 'npx' }   # on Windows plain npx is npx.ps1, which loses a package name that starts with @
    & $npx --yes $redocly lint $specFile
    if ($LASTEXITCODE) { throw 'The packaged contract did not pass the OpenAPI linter.' }
    & $npx --yes $redocly build-docs $specFile --output (Join-Path $OutDir 'index.html')
    if ($LASTEXITCODE) { throw 'Could not render index.html.' }
}

$zip = Join-Path (Split-Path -Parent $OutDir) "supplier-api-v$version.zip"
if (Test-Path $zip) { Remove-Item -Force $zip }
Compress-Archive -Path (Join-Path $OutDir '*') -DestinationPath $zip

Write-Host "Supplier API $version partner package" -ForegroundColor Cyan
Write-Host "  folder   $OutDir"
Write-Host "  zip      $zip"
Write-Host "  contract supplier-api.openapi.yaml ($inlined examples written into the file)"
if (-not $ServerUrl) { Write-Host '  note     the contract still has the placeholder address; pass -ServerUrl for a real package.' -ForegroundColor Yellow }
