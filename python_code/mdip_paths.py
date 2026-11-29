"""Central repository layout for every Python script (mirrors java_code/src/MDIPPaths.java).

MDIP/
  java_code/        Java sources, pom.xml, SQLite database (java_code/database/), Java results
  python_code/      YOLO bridge, attacks, evaluation, tests, model weights (python_code/models/)
  images/           ONLY unannotated submission images written by MDIPImageExporter
"""
import os
import shutil
import sys
from pathlib import Path

MARKER = Path("java_code") / "pom.xml"


def find_repo(start=None):
    """Repository root: the nearest folder (upwards) that contains java_code/pom.xml."""
    here = Path(start or Path.cwd()).resolve()
    for p in (here, *here.parents):
        if (p / MARKER).is_file():
            return p
    return Path(__file__).resolve().parents[1]


REPO = Path(__file__).resolve().parents[1]
JAVA_CODE = REPO / "java_code"
PYTHON_CODE = REPO / "python_code"
DATABASE_DIR = JAVA_CODE / "database"
DB = DATABASE_DIR / "mdip.sqlite"
JAVA_RESULTS = JAVA_CODE / "results"
PY_RESULTS = PYTHON_CODE / "results"
SUBMISSION_IMAGES = REPO / "images"
MODEL = PYTHON_CODE / "models" / "yolov8n.pt"


def model_path(explicit=None):
    if explicit:
        return Path(explicit).resolve()
    if MODEL.is_file():
        return MODEL
    raise FileNotFoundError(f"Local YOLO model missing: {MODEL}")


def venv_python(repo=REPO):
    """Interpreter used for YOLO/torch: MDIP_PYTHON, then python_code/.venv, then .venv, then the running interpreter."""
    env = os.environ.get("MDIP_PYTHON")
    if env:
        return env
    for rel in ("python_code/.venv/Scripts/python.exe", "python_code/.venv/bin/python", "python_code/.venv/bin/python3",
                ".venv/Scripts/python.exe", ".venv/bin/python", ".venv/bin/python3"):
        if (repo / rel).is_file():
            return str(repo / rel)
    return sys.executable or (shutil.which("python") if os.name == "nt" else shutil.which("python3")) or "python"
