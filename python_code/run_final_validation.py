"""Portable validation entry point (V5 section 43); the PowerShell scripts are optional Windows launchers.

  python python_code/run_final_validation.py --mode software       # code, tests, database, filters, GUI smoke
  python python_code/run_final_validation.py --mode experiments    # + user-supplied experiment evidence
  python python_code/run_final_validation.py --mode clean-release  # installed app + empty DB/images
  python python_code/run_final_validation.py --mode package        # static pristine distribution check (before setup)
  python python_code/run_final_validation.py --mode submission     # + validate_submission.py --mode final

Statuses: PASS, FAIL, SKIPPED (not applicable / tool missing), PENDING (needs the user's data or
action), NOT VERIFIED (cannot be checked here, e.g. interactive dialogs, other operating systems).
A missing dataset is PENDING, never PASS.
Exit code: 0 = every required check PASS, 1 = at least one FAIL, 2 = no FAIL but required checks are
PENDING / NOT VERIFIED (incomplete). Summary: python_code/results/validation/validation_summary.json

The Java <-> SQLite integration tests need the SQLite JDBC driver: MDIP_SQLITE_JAR=<jar>[<sep><slf4j jar>]
or the Maven cache (~/.m2) after one `mvn -f java_code/pom.xml compile`.
"""
from contextlib import closing
import sys
sys.dont_write_bytecode = True          # a validation run must not leave __pycache__ folders behind
import argparse
import glob
import json
import os
import platform
import re
import shutil
import sqlite3
import subprocess
import tempfile
import time
from datetime import datetime, timezone
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
JAVA_CODE, PY = REPO / "java_code", REPO / "python_code"
sys.path.insert(0, str(PY))
from mdip_paths import venv_python  # noqa: E402

JAVA_UNIT_TESTS = ("MDIPRegionEvidenceTest", "MDIPMultiObjectDiagnosisTest", "MDIPClassCBIRTest", "MDIPFilterNumericTest",
                   "MDIPDescriptorV2Test", "MDIPImageExporterNamingTest")
V5_TABLES = {"images", "detections", "descriptors", "processing_events", "processing_runs", "restoration_provenance",
             "guided_attack_runs", "attack_attempts", "export_records", "diagnoses", "adaptive_restoration_runs"}
INTERACTIVE = ("T44 GUI file selection", "T45 GUI attack confirmation", "T46 GUI restoration saving",
               "T62 GUI export dialogs and collision choice")


class Validation:
    def __init__(self, mode):
        self.mode, self.items, self.t0 = mode, [], time.time()

    def add(self, check, status, detail="", required=True):
        self.items.append(dict(check=check, status=status, detail=str(detail)[:2000], required=required))
        print(f"[{status:12}] {check}" + (f" - {str(detail)[:300]}" if detail else ""), flush=True)

    def run(self, check, cmd, cwd=REPO, env=None, timeout=3600, required=True):
        env = dict(env or os.environ, PYTHONDONTWRITEBYTECODE="1", PYTHONIOENCODING="utf-8", PYTHONUTF8="1")
        try:
            r = subprocess.run(cmd, cwd=cwd, env=env, capture_output=True, text=True, timeout=timeout,
                               encoding="utf-8", errors="replace")
        except FileNotFoundError as e:
            self.add(check, "SKIPPED", f"tool not found: {e}", required)
            return None
        except subprocess.TimeoutExpired:
            self.add(check, "FAIL", f"timeout after {timeout}s", required)
            return None
        return r


def sqlite_driver():
    env = os.environ.get("MDIP_SQLITE_JAR")
    if env:
        jars = [j for j in env.split(os.pathsep) if j and Path(j).is_file()]
        return os.pathsep.join(jars) or None
    m2 = Path.home() / ".m2/repository"
    sq = sorted(glob.glob(str(m2 / "org/xerial/sqlite-jdbc/*/sqlite-jdbc-*.jar")))
    lf = sorted(glob.glob(str(m2 / "org/slf4j/slf4j-api/*/slf4j-api-*.jar")))
    return os.pathsep.join([sq[-1]] + lf[-1:]) if sq else None


def environment(v):
    v.add("python interpreter", "PASS", f"{platform.python_version()} on {platform.system()} {platform.machine()}")
    for tool in ("java", "javac"):
        r = v.run(f"{tool} available", [tool, "-version"])
        if r is not None:
            text = [l for l in (r.stderr + r.stdout).strip().splitlines() if not l.startswith("Picked up")]
            ver = next((l for l in text if "version" in l or l.startswith("javac")), text[0] if text else "")
            m = re.search(r'(?:version "|javac )(\d+)', ver)
            ok = r.returncode == 0 and m and int(m.group(1)) >= 17
            v.add(f"{tool} >= 17", "PASS" if ok else "FAIL", ver)
    mvn = shutil.which("mvn") or shutil.which("mvn.cmd")
    v.add("maven available", "PASS" if mvn else "SKIPPED", mvn or "not on PATH (optional; javac + MDIP_SQLITE_JAR also work)",
          required=False)
    v.add("SQLite JDBC driver", "PASS" if sqlite_driver() else "SKIPPED",
          sqlite_driver() or "set MDIP_SQLITE_JAR or run mvn -f java_code/pom.xml compile once", required=False)
    py = venv_python()
    code = ("import importlib.util,sys;mods=['torch','torchvision','ultralytics','cv2','skimage','PIL','numpy'];"
            "bad=[m for m in mods if importlib.util.find_spec(m) is None];print('MISSING:'+','.join(bad) if bad else 'OK');"
            "import torch,torchvision,ultralytics,cv2,skimage,PIL,numpy;print('cuda',torch.cuda.is_available())")
    r = v.run("YOLO/torch interpreter dependencies", [py, "-c", code])
    if r is not None:
        out = (r.stdout + r.stderr).strip()
        v.add("python dependencies import (" + py + ")", "PASS" if r.returncode == 0 and "OK" in out else "FAIL", out[-400:])
    model = PY / "models/yolov8n.pt"
    v.add("local YOLO model python_code/models/yolov8n.pt", "PASS" if model.is_file() and model.stat().st_size > 1_000_000
          else "FAIL", f"{model.stat().st_size if model.is_file() else 0} bytes")


def compile_java(v, build):
    srcs = sorted(map(str, (JAVA_CODE / "src").glob("*.java")))
    tests = sorted(map(str, (JAVA_CODE / "tests").glob("*.java")))
    r = v.run("java compilation (src + tests, --release 17)",
              ["javac", "-encoding", "UTF-8", "--release", "17", "-nowarn", "-d", str(build), *srcs, *tests])
    if r is None:
        return False
    v.add("java compilation (src + tests, --release 17)", "PASS" if r.returncode == 0 else "FAIL",
          f"{len(srcs)} sources, {len(tests)} test classes" if r.returncode == 0 else r.stderr[-1500:])
    return r.returncode == 0


def java_unit_tests(v, build):
    for cls in JAVA_UNIT_TESTS:
        r = v.run(f"java test {cls}", ["java", "-Djava.awt.headless=true", "-cp", str(build), cls], timeout=600)
        if r is not None:
            last = (r.stdout.strip().splitlines() or [""])[-1]
            v.add(f"java test {cls}", "PASS" if r.returncode == 0 else "FAIL",
                  last if r.returncode == 0 else (r.stdout + r.stderr)[-800:])


def gui_smoke(v, build):
    driver = sqlite_driver()
    for case in INTERACTIVE:
        v.add(case, "NOT VERIFIED", "requires documented human acceptance (FINAL_ACCEPTANCE_CHECKLIST.md)")
    if not driver:
        v.add("GUI smoke test (automated clicks)", "SKIPPED", "needs the SQLite JDBC driver", required=True)
        return
    cmd = ["java", "-cp", os.pathsep.join([str(build), driver]), "MDIPGuiSmokeTest"]
    if platform.system() == "Linux" and not os.environ.get("DISPLAY"):
        if not shutil.which("xvfb-run"):
            v.add("GUI smoke test (automated clicks)", "SKIPPED", "no display and no xvfb-run", required=True)
            return
        cmd = ["xvfb-run", "-a"] + cmd
    with tempfile.TemporaryDirectory() as td:
        root = Path(td) / "repo"
        (root / "java_code/database").mkdir(parents=True)
        (root / "java_code/pom.xml").write_text("<project/>")
        r = v.run("GUI smoke test (automated clicks)", cmd, cwd=root, timeout=600, required=True)
    if r is not None:
        v.add("GUI smoke test (automated clicks)", "PASS" if r.returncode == 0 else "FAIL",
              (r.stdout + r.stderr).strip()[-600:], required=True)


def python_tests(v):
    env = dict(os.environ, MDIP_PYTHON=venv_python(), MDIP_VALIDATION_MODE=v.mode)
    if sqlite_driver():
        env["MDIP_SQLITE_JAR"] = sqlite_driver()
    py = venv_python()
    r = v.run("python regression + Java/SQLite integration tests",
              [py, "-m", "unittest", "discover", "-s", str(PY / "tests"), "-v"], env=env, timeout=5400)
    if r is None:
        return
    out = r.stdout + r.stderr
    m = re.search(r"Ran (\d+) tests?", out)
    skipped = re.findall(r"^(test\S+) \(([^)]*)\)\s*(?:\n[^\n]*?)?\.\.\. skipped '?([^'\n]*)", out, re.M)
    summary_skips = re.search(r"\bskipped=(\d+)\b", out)
    n_skipped = int(summary_skips.group(1)) if summary_skips else len(skipped)
    detail = f"{m.group(1) if m else '?'} tests, {n_skipped} skipped"
    if r.returncode != 0:
        fails = re.findall(r"^(?:FAIL|ERROR): (.*)$", out, re.M)
        v.add("python regression + Java/SQLite integration tests", "FAIL", detail + "; " + "; ".join(fails[:10]))
    elif not m or int(m.group(1)) == 0:
        v.add("python regression + Java/SQLite integration tests", "FAIL", "No tests executed")
    elif n_skipped:
        v.add("python regression + Java/SQLite integration tests", "NOT VERIFIED", detail)
    else:
        v.add("python regression + Java/SQLite integration tests", "PASS", detail)
    if skipped:
        v.add("skipped python tests (not counted as passed)", "SKIPPED",
              "; ".join(f"{t} ({c}): {why}" for t, c, why in skipped), required=False)
    (PY / "results/validation").mkdir(parents=True, exist_ok=True)
    (PY / "results/validation/python_tests.log").write_text(out, encoding="utf-8")


def database(v, db_path, expect_empty):
    if not db_path.is_file():
        v.add("database exists", "FAIL", str(db_path))
        return
    with closing(sqlite3.connect(db_path.resolve().as_uri() + "?mode=ro", uri=True)) as db, db:
        integrity = db.execute("PRAGMA integrity_check").fetchone()[0]
        v.add("SQLite integrity_check", "PASS" if integrity == "ok" else "FAIL", integrity)
        fk = db.execute("PRAGMA foreign_key_check").fetchall()
        v.add("SQLite foreign_key_check", "PASS" if not fk else "FAIL", f"{len(fk)} violations")
        tables = {r[0] for r in db.execute("SELECT name FROM sqlite_master WHERE type='table'")}
        missing = sorted(V5_TABLES - tables)
        v.add("V5 schema present (runs, provenance, attempts, exports, descriptors v2)", "PASS" if not missing else "FAIL",
              ", ".join(missing))
        if "descriptors" in tables:
            cols = {r[1] for r in db.execute("PRAGMA table_info(descriptors)")}
            v.add("descriptor versioning columns", "PASS" if {"descriptor_version", "edge_bins"} <= cols else "FAIL")
            if "images" in tables:
                bad = db.execute("SELECT COUNT(*) FROM images i LEFT JOIN descriptors d ON d.image_id=i.id "
                                 "WHERE d.image_id IS NULL OR COALESCE(d.descriptor_version,1)<2").fetchone()[0]
                v.add("every image has a current (v2) descriptor", "PASS" if not bad else "FAIL", f"{bad} missing/outdated")
        if expect_empty:
            counts = {t: db.execute(f"SELECT COUNT(*) FROM {t}").fetchone()[0] for t in sorted(tables)
                      if t != "sqlite_sequence"}
            nonempty = {t: n for t, n in counts.items() if n}
            v.add("clean release: database contains no records", "PASS" if not nonempty else "FAIL", nonempty or "all tables empty")


def clean_release(v, strict_package=False):
    images = [p.name for p in (REPO / "images").iterdir() if p.name != ".gitkeep"] if (REPO / "images").is_dir() else ["<missing>"]
    v.add("clean release: images/ is empty", "PASS" if not images else "FAIL", ", ".join(images))
    preload = [str(p.relative_to(REPO)) for p in (JAVA_CODE / "database").rglob("*")
               if p.is_file() and p.suffix.lower() in (".png", ".jpg", ".jpeg", ".bmp", ".webp")]
    v.add("clean release: no preloaded images in java_code/database", "PASS" if not preload else "FAIL", ", ".join(preload[:10]))
    results = [p for p in (JAVA_CODE / "results").rglob("*") if p.is_file() and p.name != ".gitkeep"] + \
              [p for p in (PY / "results").rglob("*") if p.is_file() and p.name != ".gitkeep" and "validation" not in p.parts]
    v.add("clean release: no historical experiment outputs", "PASS" if not results else "FAIL",
          ", ".join(str(p.relative_to(REPO)) for p in results[:10]))
    if strict_package:
        junk = generated_artifacts(REPO)
        v.add("clean release: no caches, virtual environments or compiled classes", "PASS" if not junk else "FAIL", ", ".join(junk[:10]))
    else:
        v.add("installed clean release: runtime-generated files permitted", "PASS",
              "Use --mode package on an uninstalled distribution to check absence of .venv, target and caches.")


EXCLUDED_SCAN_DIRS = {".git", ".idea", ".venv", "venv", "__pycache__", "target", "out", "build", "dist",
                      ".pytest_cache", "site-packages", "results", "database", "legacy_scripts", "archive"}


def source_files(root):
    """Only project-authored executable source; never walk dependency/build trees."""
    for current, dirs, files in os.walk(root):
        dirs[:] = [d for d in dirs if d not in EXCLUDED_SCAN_DIRS]
        for name in files:
            p = Path(current) / name
            if p.suffix.lower() in (".java", ".py", ".ps1", ".sh"):
                yield p


def generated_artifacts(root):
    found = []
    for current, dirs, files in os.walk(root):
        dirs[:] = [d for d in dirs if d not in {".git", ".idea"}]
        for d in list(dirs):
            if d in {".venv", "venv", "target", "__pycache__", ".pytest_cache"}:
                found.append(str((Path(current) / d).relative_to(root)))
                dirs.remove(d)
        found.extend(str((Path(current) / f).relative_to(root)) for f in files if f.endswith((".class", ".pyc", ".pyo")))
    return sorted(found)


def portable_source_paths(v):
    hard = []
    # Windows user folders, Linux home folders and macOS user folders written into source code
    patterns = re.compile(r"[A-Za-z]:[\\/]+Users[\\/]+[A-Za-z0-9_.-]|/" + r"home/[A-Za-z0-9_.-]+/|/" + r"Users/[A-Za-z]", re.IGNORECASE)
    for p in list(source_files(JAVA_CODE)) + list(source_files(PY)):
        if patterns.search(p.read_text(encoding="utf-8", errors="replace")):
            hard.append(str(p.relative_to(REPO)))
    v.add("no hard-coded local machine paths", "PASS" if not hard else "FAIL", ", ".join(hard))


def experiments(v):
    """Evidence produced by the user's own experiments; absent evidence is PENDING, never PASS."""
    db_path = JAVA_CODE / "database/mdip.sqlite"
    with closing(sqlite3.connect(db_path.resolve().as_uri() + "?mode=ro", uri=True)) as db, db:
        def count(q):
            try:
                return db.execute(q).fetchone()[0]
            except sqlite3.Error:
                return 0
        verified = count("SELECT COUNT(*) FROM guided_attack_runs WHERE attack_outcome='TARGETED_SUCCESS'")
        attempts = count("SELECT COUNT(*) FROM attack_attempts")
        comparisons = count("SELECT COUNT(DISTINCT comparison_id) FROM attack_attempts WHERE origin='compare_attacks'")
        runs = count("SELECT COUNT(*) FROM processing_runs WHERE status='COMPLETE'")
    v.add("verified targeted attacks recorded", "PASS" if verified >= 2 else "PENDING", f"{verified} (recommended >= 2)")
    v.add("attack attempts recorded (all outcomes)", "PASS" if attempts else "PENDING", attempts)
    v.add("noise vs I-FGSM comparison pairs registered", "PASS" if comparisons >= 10 else "PENDING", f"{comparisons} (recommended >= 10)")
    v.add("complete defensive processing runs", "PASS" if runs else "PENDING", runs)
    py = venv_python()
    r = v.run("recovery parameter study (aggregate_recovery.py)", [py, str(PY / "evaluation/aggregate_recovery.py")])
    if r is not None:
        out = r.stdout + r.stderr
        status = "FAIL" if r.returncode else ("PENDING" if "none (no eligible data)" in out else "PASS")
        v.add("recovery parameter study (aggregate_recovery.py)", status, out.strip()[-400:])
    metrics = PY / "results/evaluation/test/metrics.json"
    if metrics.is_file():
        m = json.loads(metrics.read_text(encoding="utf-8"))
        n = m.get("overall", {}).get("cases", 0)
        v.add("independent held-out anomaly evaluation", "PASS" if n else "PENDING", f"{n} test cases")
    else:
        v.add("independent held-out anomaly evaluation", "PENDING", "run python_code/evaluation/evaluate_partitioned.py")


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--mode", choices=("software", "experiments", "clean-release", "submission", "package"), default="software")
    ap.add_argument("--skip-python-tests", action="store_true", help="faster run (reported as SKIPPED)")
    a = ap.parse_args()
    v = Validation(a.mode)
    if a.mode != "package":
        environment(v)
        with tempfile.TemporaryDirectory() as td:
            build = Path(td) / "classes"
            if compile_java(v, build):
                java_unit_tests(v, build)
                gui_smoke(v, build)
        if a.skip_python_tests:
            v.add("python regression + Java/SQLite integration tests", "SKIPPED", "--skip-python-tests")
        else:
            python_tests(v)
    database(v, JAVA_CODE / "database/mdip.sqlite", expect_empty=a.mode in ("clean-release", "package"))
    portable_source_paths(v)
    if a.mode in ("clean-release", "package"):
        clean_release(v, strict_package=a.mode == "package")
    if a.mode in ("experiments", "submission"):
        experiments(v)
    if a.mode in ("clean-release", "submission", "package"):
        mode = "final" if a.mode == "submission" else "development"
        r = v.run("submission validation", [sys.executable, str(PY / "validate_submission.py"), "--mode", mode])
        if r is not None:
            status = {0: "PASS", 1: "FAIL", 2: "PENDING"}.get(r.returncode, "FAIL")
            if mode == "development" and r.returncode == 0 and "PENDING" in r.stdout:
                status = "PENDING"
            v.add(f"submission validation ({mode})", status, r.stdout.strip().splitlines()[-1] if r.stdout.strip() else "",
                  required=a.mode == "submission")
    if a.mode != "package":
        v.add("Other operating systems", "NOT VERIFIED", "this validation executed on " + platform.system(), required=False)
    required = [i for i in v.items if i["required"]]
    fail = any(i["status"] == "FAIL" for i in v.items)
    incomplete = any(i["status"] in ("PENDING", "NOT VERIFIED", "SKIPPED") for i in required)
    code = 1 if fail else (2 if incomplete else 0)
    counts = {}
    for i in v.items:
        counts[i["status"]] = counts.get(i["status"], 0) + 1
    summary = dict(tool="run_final_validation", mode=a.mode, generated_utc=datetime.now(timezone.utc).isoformat(),
                   platform=f"{platform.system()} {platform.release()} {platform.machine()}", python=platform.python_version(),
                   seconds=round(time.time() - v.t0, 1), overall={0: "PASS", 1: "FAIL", 2: "INCOMPLETE"}[code],
                   exit_code=code, counts=counts, items=v.items)
    out = PY / "results/validation/validation_summary.json"
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(summary, indent=2), encoding="utf-8")
    print(f"\nOVERALL: {summary['overall']} {counts} -> {out}")
    sys.exit(code)


if __name__ == "__main__":
    main()
