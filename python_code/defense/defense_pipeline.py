"""Portable CLI for the Java defense pipeline and optional database YOLO sweep.

Every call creates a NEW processing run: results/java/defense/<image-key>/<run-id>/
(see MDIPRuns.java). The run directory is printed at the end.

  python defense/defense_pipeline.py poisoned.png --clean clean.png
  python defense/defense_pipeline.py poisoned.png --clean clean.png --poisoned-id 6 --clean-id 1

Java is started through Maven by default; pass --classpath (or set MDIP_JAVA_CP) to use
`java -cp <classes><sep><sqlite-jdbc.jar>` directly.
"""
import argparse
import os
import re
import shutil
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "python_code"))
from java_runner import direct_command, wire_args, write_utf8


def java_command(cls, args, classpath):
    if classpath:
        java = shutil.which("java")
        if not java:
            raise SystemExit("java not found on PATH")
        return direct_command(java, classpath, cls, *args)
    mvn = shutil.which("mvn.cmd" if os.name == "nt" else "mvn") or shutil.which("mvn")
    if not mvn:
        raise SystemExit("Maven not found. Install Maven or pass --classpath / MDIP_JAVA_CP.")
    # Only ASCII wire tokens enter Maven; Java decodes the original arguments.
    return [mvn, "-q", "-f", str(ROOT / "java_code/pom.xml"), "compile", "exec:java", "-Dexec.mainClass=MDIPUnicodeLauncher",
            "-Dexec.args=" + " ".join(wire_args(cls, *args)[1:])]


def run(cls, args, classpath, env):
    proc = subprocess.run(java_command(cls, args, classpath), cwd=ROOT, env=env,
                          capture_output=True, text=True, encoding="utf-8", errors="replace")
    write_utf8(sys.stdout, proc.stdout)
    write_utf8(sys.stderr, proc.stderr)
    if proc.returncode != 0:
        raise SystemExit(f"{cls} failed with exit code {proc.returncode}")
    return proc.stdout


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("poisoned", type=Path)
    p.add_argument("--clean", type=Path)
    p.add_argument("--poisoned-id", type=int)
    p.add_argument("--clean-id", type=int)
    p.add_argument("--classpath", default=os.environ.get("MDIP_JAVA_CP"))
    a = p.parse_args()
    if (a.poisoned_id is None) != (a.clean_id is None):
        p.error("Both database IDs are required for YOLO sweep")
    if a.poisoned_id is not None and a.clean is None:
        p.error("--clean is required for database sweep")
    paths = [a.poisoned.resolve()] + ([a.clean.resolve()] if a.clean else [])
    for path in paths:
        if not path.is_file():
            p.error(f"Missing image: {path}")
    env = dict(os.environ, MDIP_PYTHON=os.environ.get("MDIP_PYTHON", sys.executable))
    java_args = list(paths) + (["--image-id", a.poisoned_id] if a.poisoned_id is not None else [])
    out = run("MDIPJava", java_args, a.classpath, env)
    match = re.search(r"^RUN_DIR: (.+)$", out, re.MULTILINE)
    if not match:
        raise SystemExit("MDIPJava did not report its run directory; no sweep was started.")
    folder = Path(match.group(1).strip())
    if a.poisoned_id is not None:
        run("MDIPFilterSweep", ["run", a.poisoned_id, a.clean_id, folder], a.classpath, env)
    print(f"Processing run: {folder}")


if __name__ == "__main__":
    main()
