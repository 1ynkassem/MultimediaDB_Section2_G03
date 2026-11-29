# Kept for compatibility: runs the software-only validation (compilation, all tests, database checks).
& (Join-Path $PSScriptRoot 'RUN_FINAL_VALIDATION.ps1') -Mode software
exit $LASTEXITCODE
