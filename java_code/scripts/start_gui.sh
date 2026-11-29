#!/usr/bin/env bash
# Start the MDIP Java Swing GUI on Linux/macOS from any folder.
set -euo pipefail
REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$REPO"
# Java needs a UTF-8 locale for folder names with non-ASCII characters (sun.jnu.encoding).
if [ -z "${LC_ALL:-}${LANG:-}" ]; then
  if [ "$(uname)" = "Darwin" ]; then export LANG=en_US.UTF-8; else export LANG=C.UTF-8; fi
fi
if [ -z "${MDIP_PYTHON:-}" ]; then
  [ -x python_code/.venv/bin/python ] || { echo "Run java_code/scripts/setup_unix.sh first or set MDIP_PYTHON"; exit 1; }
  export MDIP_PYTHON="$REPO/python_code/.venv/bin/python"
fi
exec mvn -q -f java_code/pom.xml compile exec:java -Dexec.mainClass=MDIPDesktopGUI
