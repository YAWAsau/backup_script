[CmdletBinding()]
param(
    [switch]$Check,
    [ValidateSet('All', 'Dex', 'Rust')][string]$Component = 'All'
)
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
& (Join-Path $PSScriptRoot 'sync_version.ps1') -Check
$runtimePrefix = if (Test-Path -LiteralPath (Join-Path $PSScriptRoot 'tools/tools.sh') -PathType Leaf) { 'tools/' } else { '' }
$artifacts = [ordered]@{ 'dex_check.sh' = ($runtimePrefix + 'dex_check.sh') }
if ($Component -in @('All', 'Dex')) { $artifacts['classes.dex'] = 'dex/classes.dex' }
if ($Component -in @('All', 'Rust')) { $artifacts['speednative'] = 'rust/out/speednative' }
$mode = if ($Check) { 'check' } else { 'sync' }
$arguments = @($mode)
if ($Component -eq 'All') { $arguments += '--all' }
foreach ($entry in $artifacts.GetEnumerator()) {
    $arguments += @('--artifact', $entry.Key, (Join-Path $PSScriptRoot $entry.Value))
}
& python -X utf8 (Join-Path $PSScriptRoot 'ci/runtime_hashes.py') @arguments
if ($LASTEXITCODE -ne 0) { throw 'Runtime artifact synchronization failed' }
Write-Host "Runtime SHA manifest: $($artifacts.Keys -join ', ')"
