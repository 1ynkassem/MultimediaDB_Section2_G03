#!/usr/bin/env bash
# MDIP setup for Linux and macOS. Can be started from any folder: bash java_code/scripts/setup_unix.sh
# Needs: JDK 17+, Maven 3.8+, Python 3.11 (python3.11 or python3). CPU only, no GPU required.
set -euo pipefail
REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$REPO"
# Java needs a UTF-8 locale for folder names with non-ASCII characters (sun.jnu.encoding).
if [ -z "${LC_ALL:-}${LANG:-}" ]; then
  if [ "$(uname)" = "Darwin" ]; then export LANG=en_US.UTF-8; else export LANG=C.UTF-8; fi
fi
command -v java >/dev/null && command -v javac >/dev/null && command -v mvn >/dev/null || { echo "Install JDK 17+ and Maven first"; exit 1; }
PY_BOOT="$(command -v python3.11 || command -v python3)"
[ -x python_code/.venv/bin/python ] || "$PY_BOOT" -m venv python_code/.venv
python_code/.venv/bin/python -m pip install -r python_code/requirements.txt
python_code/.venv/bin/python -c "import torch, torchvision, ultralytics, cv2, skimage; print('Python dependencies OK; CUDA:', torch.cuda.is_available())"
python_code/.venv/bin/python -c "from pathlib import Path; import os; from ultralytics import YOLO; p=Path('python_code/models'); p.mkdir(parents=True, exist_ok=True); os.chdir(p); YOLO('yolov8n.pt')"
mvn -q -f java_code/pom.xml compile
mvn -q -f java_code/pom.xml exec:java -Dexec.mainClass=MDIPDatabase -Dexec.args=init
echo "Setup complete. Start the GUI with: bash java_code/scripts/start_gui.sh"
