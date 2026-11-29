"""Run MDIP Java classes from Python scripts (portable).

Order: MDIP_JAVA_CP (explicit classpath) -> java_code/target/classes + SQLite JDBC from ~/.m2 (after one
`mvn -f java_code/pom.xml compile`) -> Maven exec:java. MDIP_PYTHON is passed to Java so the YOLO bridge
uses the same interpreter as this script.
"""
import base64
import glob
import os
import shutil
import subprocess
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]


def classpath():
    env = os.environ.get("MDIP_JAVA_CP")
    if env:
        return env
    classes = REPO / "java_code/target/classes"
    sqlite = os.environ.get("MDIP_SQLITE_JAR")
    if not sqlite:
        m2 = Path.home() / ".m2/repository"
        jars = sorted(glob.glob(str(m2 / "org/xerial/sqlite-jdbc/*/sqlite-jdbc-*.jar")))
        slf = sorted(glob.glob(str(m2 / "org/slf4j/slf4j-api/*/slf4j-api-*.jar")))
        sqlite = os.pathsep.join(jars[-1:] + slf[-1:]) if jars else None
    if classes.is_dir() and sqlite:
        return os.pathsep.join([str(classes), sqlite])
    return None


def wire_args(cls, *args):
    """ASCII-only argument tokens; preserve spaces, Unicode, quotes and empty strings."""
    return ["MDIPUnicodeLauncher", cls, *("u8_" + base64.urlsafe_b64encode(str(a).encode("utf-8")).decode("ascii") for a in args)]


def direct_command(java, cp, cls, *args):
    return [java, "-Djava.awt.headless=true", "-cp", cp, *wire_args(cls, *args)]


def command(cls, *args):
    cp = classpath()
    if cp:
        return direct_command(shutil.which("java") or "java", cp, cls, *args)
    mvn = shutil.which("mvn") or shutil.which("mvn.cmd")
    if not mvn:
        raise SystemExit("No Java classpath: set MDIP_JAVA_CP, or install Maven and run mvn -f java_code/pom.xml compile.")
    return [mvn, "-q", "-f", str(REPO / "java_code/pom.xml"), "compile", "exec:java", "-Dexec.mainClass=MDIPUnicodeLauncher",
            "-Dexec.args=" + " ".join(wire_args(cls, *args)[1:])]


def write_utf8(stream, text):
    # A real console can already display Unicode; redirected legacy streams may not.
    if hasattr(stream, "reconfigure"):
        stream.reconfigure(encoding="utf-8")
    stream.write(text)


def run(cls, *args, check=True, quiet=False):
    env = dict(os.environ, MDIP_PYTHON=os.environ.get("MDIP_PYTHON", sys.executable), PYTHONIOENCODING="utf-8", PYTHONUTF8="1")
    proc = subprocess.run(command(cls, *args), cwd=REPO, env=env, capture_output=True, text=True,
                          encoding="utf-8", errors="replace")
    if not quiet:
        write_utf8(sys.stdout, proc.stdout)
        write_utf8(sys.stderr, proc.stderr)
    if check and proc.returncode != 0:
        raise RuntimeError(f"{cls} {' '.join(map(str, args))} failed with exit {proc.returncode}:\n{proc.stdout[-2000:]}{proc.stderr[-2000:]}")
    return proc
