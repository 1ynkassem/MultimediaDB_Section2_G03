# MDIP setup for Windows (PowerShell 5.1+ / 7). Can be started from any folder:
#   powershell -ExecutionPolicy Bypass -File java_code\scripts\SETUP_WINDOWS.ps1
# Needs: JDK 17+, Maven 3.8+, Python 3.11 (py launcher). CPU only, no GPU required.
$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
Set-Location $repo
function Run-Native([string]$what, [scriptblock]$cmd) { & $cmd; if ($LASTEXITCODE -ne 0) { throw "$what failed (exit $LASTEXITCODE)" } }
Get-Command java, javac, mvn -ErrorAction Stop | Out-Null
$venvPython = Join-Path $repo 'python_code\.venv\Scripts\python.exe'
if (!(Test-Path $venvPython)) { Run-Native 'venv' { py -3.11 -m venv (Join-Path $repo 'python_code\.venv') } }
Run-Native 'pip install' { & $venvPython -m pip install -r (Join-Path $repo 'python_code\requirements.txt') }
Run-Native 'import check' { & $venvPython -c "import torch, torchvision, ultralytics, cv2, skimage; print('Python dependencies OK; CUDA:', torch.cuda.is_available())" }
Run-Native 'YOLO model setup' { & $venvPython -c "from pathlib import Path; import os; from ultralytics import YOLO; p=Path('python_code/models'); p.mkdir(parents=True, exist_ok=True); os.chdir(p); YOLO('yolov8n.pt')" }
Run-Native 'Java compile' { mvn -q -f java_code\pom.xml compile }
Run-Native 'Database init/migrate' { mvn -q -f java_code\pom.xml exec:java '-Dexec.mainClass=MDIPDatabase' '-Dexec.args=init' }
Write-Host 'Setup complete. Start the GUI with java_code\scripts\START_GUI.ps1' -ForegroundColor Green
