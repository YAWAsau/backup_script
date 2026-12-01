[CmdletBinding()]
param([string]$Ndk, [string]$Sdk, [switch]$Clean)
$ErrorActionPreference = 'Stop'
$hostExe = (Get-Process -Id $PID).Path
$arguments = @((Join-Path $PSScriptRoot 'cache.py'), '--build', '--powershell', $hostExe)
if ($Clean) { $arguments += '--clean' }
$arguments += '--'
if ($Ndk) { $arguments += @('-Ndk', $Ndk) }
if ($Sdk) { $arguments += @('-Sdk', $Sdk) }
& python @arguments
if ($LASTEXITCODE -ne 0) { throw "Managed native build failed: $LASTEXITCODE" }
