# Optional Windows launcher for python_code\run_final_validation.py (the portable entry point).
#   powershell -ExecutionPolicy Bypass -File java_code\scripts\RUN_FINAL_VALIDATION.ps1 -Mode software
param([ValidateSet('software','experiments','clean-release','submission','package')][string]$Mode = 'software')
$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
Set-Location $repo
$venvPython = Join-Path $repo 'python_code\.venv\Scripts\python.exe'
$python = if (Test-Path $venvPython) { $venvPython } else { 'python' }
if ($Mode -ne 'package') {
    mvn -q -f java_code\pom.xml dependency:resolve | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Maven dependency resolution failed.' }
}
$env:PYTHONIOENCODING = 'utf-8'
$env:PYTHONUTF8 = '1' 
& $python python_code\run_final_validation.py --mode $Mode
exit $LASTEXITCODE
