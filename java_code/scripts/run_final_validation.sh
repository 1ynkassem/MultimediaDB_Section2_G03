#!/usr/bin/env bash
# Linux/macOS launcher for python_code/run_final_validation.py: bash java_code/scripts/run_final_validation.sh [mode]
set -uo pipefail
REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$REPO"
# Java needs a UTF-8 locale for folder names with non-ASCII characters (sun.jnu.encoding).
if [ -z "${LC_ALL:-}${LANG:-}" ]; then
  if [ "$(uname)" = "Darwin" ]; then export LANG=en_US.UTF-8; else export LANG=C.UTF-8; fi
fi
PY="python_code/.venv/bin/python"; [ -x "$PY" ] || PY="$(command -v python3 || command -v python)"
command -v mvn >/dev/null && mvn -q -f java_code/pom.xml dependency:resolve >/dev/null 2>&1
"$PY" python_code/run_final_validation.py --mode "${1:-software}"
