# Usage: ./cargo.ps1 check --locked --offline --target aarch64-linux-android
# All remaining arguments are passed to the official toolchain Cargo.
& python (Join-Path $PSScriptRoot 'cache.py') -- @args
exit $LASTEXITCODE
