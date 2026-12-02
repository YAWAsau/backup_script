[CmdletBinding()]
param(
    [string]$JavaHome = '',
    [string]$SdkRoot = '',
    [string]$Ndk = '',
    [string]$SigningDir = '',
    [string]$WebviewLicenseMetadata = '',
    [string]$DexLicenseMetadata = '',
    [switch]$Offline
)
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
& python -X utf8 (Join-Path $PSScriptRoot 'restore_upstream.py') --check
if ($LASTEXITCODE -ne 0) { throw 'Bundled upstream source integrity check failed.' }
& (Join-Path $PSScriptRoot 'sync_version.ps1')
& python -X utf8 (Join-Path $PSScriptRoot 'ci/generate_capabilities.py')
if ($LASTEXITCODE -ne 0) { throw 'Capability generation failed.' }
$hostExe = Join-Path $PSHOME 'pwsh.exe'
if (-not (Test-Path -LiteralPath $hostExe)) { $hostExe = Join-Path $PSHOME 'powershell.exe' }

# Pinned dependency metadata is shared by the native license screens.
if ($WebviewLicenseMetadata -or $DexLicenseMetadata) {
    if (-not $WebviewLicenseMetadata -or -not $DexLicenseMetadata) { throw 'Both component license metadata files are required.' }
    & python -X utf8 (Join-Path $PSScriptRoot 'ci/generate_licenses.py') --import-metadata $WebviewLicenseMetadata $DexLicenseMetadata
} else {
    & python -X utf8 (Join-Path $PSScriptRoot 'ci/generate_licenses.py') --check
}
if ($LASTEXITCODE -ne 0) { throw "License catalogue validation failed: $LASTEXITCODE" }

# Pin the signer before building Dex. Package the APK after synchronizing both backends.
function Test-BuildJdk([string]$Directory) {
    if (-not $Directory) { return $false }
    foreach ($file in 'bin/java.exe','bin/javac.exe','bin/keytool.exe','release') {
        if (-not (Test-Path -LiteralPath (Join-Path $Directory $file) -PathType Leaf)) { return $false }
    }
    $release = Get-Content -LiteralPath (Join-Path $Directory 'release') -Raw
    return ($release -match '(?m)^JAVA_VERSION="(\d+)' -and [int]$Matches[1] -ge 21)
}
if (-not $JavaHome) { $JavaHome = $env:JAVA_HOME }
if (-not $JavaHome) {
    $javac = Get-Command javac.exe -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
    $candidates = @(
        if ($javac) { Split-Path -Parent (Split-Path -Parent $javac.Source) }
        Get-ChildItem -Directory -Path "$env:ProgramFiles/Eclipse Adoptium/jdk-*","$env:ProgramFiles/Java/jdk-*" -ErrorAction SilentlyContinue |
            Sort-Object LastWriteTime -Descending | Select-Object -ExpandProperty FullName
        "$env:ProgramFiles/Android/Android Studio/jbr"
    )
    $JavaHome = $candidates | Where-Object { Test-BuildJdk $_ } | Select-Object -First 1
}
if (-not (Test-BuildJdk $JavaHome)) { throw 'Set JAVA_HOME or -JavaHome to a JDK 21+ installation.' }
Write-Host "Build JDK: $JavaHome"
$env:JAVA_HOME = $JavaHome
if (-not $SigningDir) {
    $SigningDir = Join-Path ([Environment]::GetFolderPath('UserProfile')) '.codex/speedbackup-signing'
    & python -c "import sys; from pathlib import Path; sys.path.insert(0, sys.argv[1]); from release import verify_signing_identity; verify_signing_identity(Path(sys.argv[2]), Path(sys.argv[3]))" (Join-Path $PSScriptRoot 'ci') $JavaHome $SigningDir
    if ($LASTEXITCODE -ne 0) { throw 'Original APK signing identity required for the default build.' }
}
$env:SPEEDBACKUP_SIGNING_DIR = [IO.Path]::GetFullPath($SigningDir)
& python -X utf8 (Join-Path $PSScriptRoot 'configure_signing.py') --directory $env:SPEEDBACKUP_SIGNING_DIR
if ($LASTEXITCODE -ne 0) { throw 'Developer signing identity setup failed.' }
if ($SdkRoot) { $env:ANDROID_HOME = $SdkRoot }
$dexArgs = @('-NoLogo', '-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', (Join-Path $PSScriptRoot 'dex/build_dex.ps1'), '-NoDaemon')
if ($JavaHome) { $dexArgs += @('-JavaHome', $JavaHome) }
if ($SdkRoot) { $dexArgs += @('-SdkRoot', $SdkRoot) }
if ($Offline) { $dexArgs += '-Offline' }
& $hostExe @dexArgs
if ($LASTEXITCODE -ne 0) { throw "Dex build failed: $LASTEXITCODE" }

$nativeArgs = @('-NoLogo', '-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', (Join-Path $PSScriptRoot 'rust/build.ps1'))
if ($Ndk) { $nativeArgs += @('-Ndk', $Ndk) }
if ($SdkRoot) { $nativeArgs += @('-Sdk', $SdkRoot) }
& $hostExe @nativeArgs
if ($LASTEXITCODE -ne 0) { throw "Native build failed: $LASTEXITCODE" }

& (Join-Path $PSScriptRoot 'sync_artifacts.ps1')
& (Join-Path $PSScriptRoot 'sync_artifacts.ps1') -Check
$apkBuildArgs = @()
if (-not $Offline) { $apkBuildArgs += '--online' }
& python -X utf8 (Join-Path $PSScriptRoot 'webview/build.py') @apkBuildArgs
if ($LASTEXITCODE -ne 0) { throw "Native APK build/verification failed: $LASTEXITCODE" }

Write-Host "Build complete: $([IO.File]::ReadAllText((Join-Path $PSScriptRoot 'VERSION')).Trim())"
