# Start the MDIP Java Swing GUI (Windows). Can be started from any folder.
$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
Set-Location $repo
$venvPython = Join-Path $repo 'python_code\.venv\Scripts\python.exe'
if (!(Test-Path $venvPython) -and -not $env:MDIP_PYTHON) { throw 'Run java_code\scripts\SETUP_WINDOWS.ps1 first or set MDIP_PYTHON.' }
if (-not $env:MDIP_PYTHON) { $env:MDIP_PYTHON = $venvPython }
$env:PYTHONIOENCODING = 'utf-8'
$env:PYTHONUTF8 = '1'
mvn -q -f java_code\pom.xml compile exec:java '-Dexec.mainClass=MDIPDesktopGUI'
if ($LASTEXITCODE -ne 0) { throw 'GUI launch failed; inspect the Maven/Python output above.' }
