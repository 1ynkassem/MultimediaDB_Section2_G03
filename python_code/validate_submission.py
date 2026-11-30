"""Validate the GitHub submission layout and the exported submission images (V5 section 44).

  python python_code/validate_submission.py                 # development mode (missing deliverables: PENDING)
  python python_code/validate_submission.py --mode final    # final mode (missing deliverables: FAIL)
  python python_code/validate_submission.py --mode software-package  # submitted software/images only

Checks: required top-level folders and files, Java and Python implementation present, every file in
images/ follows one of Dr. Al Akl's three name formats, is a genuine PNG, has a valid confidence,
matches the provenance recorded by MDIPImageExporter (table export_records: selected record with the
same file name and SHA-256), consistent outcome semantics (attacked: actual result differs from the
original; repaired: repaired label equals the original), no duplicate image content, and the presence of
report.pdf and 45sec_video.mp4. Statuses: PASS, FAIL, PENDING, SKIPPED, NOT VERIFIED.
Summary: python_code/results/validation/submission_validation.json
Exit code: 0 = no FAIL (final mode: everything PASS), 1 = FAIL, 2 = PENDING items remain (final mode).
"""
from contextlib import closing
import argparse
import csv
import hashlib
import json
import re
import sqlite3
import sys
from collections import defaultdict
from datetime import datetime, timezone
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
LABEL = r"[a-z0-9]+(?:-[a-z0-9]+)*"
CONF = r"(?:0\.\d\d|1\.00)"
PATTERNS = {   # identical to MDIPImageExporter.ORIGINAL_NAME / ATTACKED_NAME / REPAIRED_NAME
    "ATTACKED": re.compile(rf"^({LABEL})_({CONF})_to_({LABEL})_({CONF})_([a-z0-9]+)_([a-z0-9]+)\.png$"),
    "REPAIRED": re.compile(rf"^({LABEL})_({LABEL})_({LABEL})_({CONF})_([a-z0-9]+)\.png$"),
    "ORIGINAL": re.compile(rf"^({LABEL})_({CONF})\.png$"),
}
ARCHIVED_MANIFEST = Path("java_code/docs/evidence/java_code/results/export/submission_manifest.csv")
PNG_MAGIC = b"\x89PNG\r\n\x1a\n"
IGNORED = {".gitkeep"}
TOP_LEVEL = {"java_code", "python_code", "images", "report.pdf", "45sec_video.mp4"}
TOP_LEVEL_TOLERATED = {".git", ".gitignore", ".gitattributes", ".github", ".idea"}


def classify(name):
    for kind, pat in PATTERNS.items():
        m = pat.match(name)
        if m:
            return kind, m
    return None, None


class Report:
    def __init__(self):
        self.items = []

    def add(self, check, status, detail=""):
        self.items.append({"check": check, "status": status, "detail": detail})
        print(f"[{status:12}] {check}" + (f" - {detail}" if detail else ""))

    def counts(self):
        c = defaultdict(int)
        for i in self.items:
            c[i["status"]] += 1
        return dict(c)


def png_ok(path):
    data = path.read_bytes()
    if not data.startswith(PNG_MAGIC):
        return False, "not a PNG file (signature)"
    try:
        from PIL import Image
        with Image.open(path) as im:
            im.verify()
        with Image.open(path) as im:
            if im.format != "PNG":
                return False, f"decoded as {im.format}"
            if im.mode not in ("RGB", "RGBA", "L", "P"):
                return False, f"unexpected mode {im.mode}"
    except ImportError:
        return False, "Pillow not installed; PNG decoding cannot be verified"
    except Exception as e:  # noqa: BLE001
        return False, f"undecodable PNG: {e}"
    return True, ""


def provenance(db_path):
    if not db_path.is_file():
        return None
    with closing(sqlite3.connect(db_path.resolve().as_uri() + "?mode=ro", uri=True)) as db, db:
        if not db.execute("SELECT 1 FROM sqlite_master WHERE name='export_records'").fetchone():
            return {}
        rows = db.execute("SELECT filename, kind, sha256, original_label, attacked_label, result_label, confidence, model, "
                          "algorithm, image_id FROM export_records WHERE selected=1").fetchall()
    out = {}
    for r in rows:
        out[r[0]] = dict(kind=r[1], sha256=r[2], original=r[3], attacked=r[4], result=r[5], confidence=r[6], model=r[7],
                         algorithm=r[8], image_id=r[9])
    return out


def archived_manifests(path):
    """All archived export manifests: the first cohort plus later dated cohorts
    (submission_manifest_*.csv) written by MDIPImageExporter in other databases."""
    return [path] + sorted(path.parent.glob(path.stem + "_*" + path.suffix))


def archived_provenance(path):
    """Historical export manifests, not a replacement for a populated live database."""
    out = {}
    for manifest in archived_manifests(path):
        out.update(_archived_rows(manifest, out))
    return out


def _archived_rows(path, seen):
    out = {}
    with path.open(encoding="utf-8-sig", newline="") as fp:
        for row in csv.DictReader(fp):
            name = row["filename"]
            if name in out or name in seen:
                raise ValueError("duplicate archived filename: " + name)
            if not re.fullmatch(r"[0-9a-f]{64}", row["sha256"]):
                raise ValueError("invalid archived SHA-256: " + name)
            out[name] = dict(kind=row["kind"], sha256=row["sha256"],
                             original=row["original_label"], attacked=row["attacked_label"],
                             result=row["result_label"], confidence=float(row["confidence"]),
                             model=row["model"] or None, algorithm=row["algorithm"] or None,
                             image_id=int(row["image_id"]))
    return out


def validate(repo, mode, db_path):
    rep = Report()
    final = mode == "final"
    software_package = mode == "software-package"
    archive_path = repo / ARCHIVED_MANIFEST
    archived_layout = archive_path.is_file()
    missing_deliverable = "FAIL" if final or software_package else "PENDING"
    # ---- structure
    for d in ("java_code", "python_code", "images"):
        rep.add(f"directory {d}/", "PASS" if (repo / d).is_dir() else "FAIL")
    extra = sorted(p.name for p in repo.iterdir() if p.name not in TOP_LEVEL | TOP_LEVEL_TOLERATED)
    rep.add("top level contains only java_code/, python_code/, images/, report.pdf, 45sec_video.mp4",
            "PASS" if not extra else "FAIL", ", ".join(extra))
    java_required = ["pom.xml", "src/MDIPDesktopGUI.java", "src/MDIPJava.java", "src/MDIPDatabase.java",
                     "src/MDIPDiagnosis.java", "src/MDIPClassCBIR.java", "src/MDIPImageExporter.java",
                     "src/MDIPAdaptiveRecovery.java", "src/MDIPLogImporter.java", "database/mdip.sqlite"]
    # The instructor's submission excludes the full development DB and model.
    # Check the installation mechanism instead of requiring those binaries in Git.
    if archived_layout or software_package:
        java_required.remove("database/mdip.sqlite")
        java_required += ["scripts/SETUP_WINDOWS.ps1", "scripts/setup_unix.sh", "README.md"]
    miss = [f for f in java_required if not (repo / "java_code" / f).is_file()]
    rep.add("java_code/ contains the Java implementation", "PASS" if not miss else "FAIL", ", ".join(miss))
    py_required = ["requirements.txt", "bridge/guided_attack.py", "bridge/yolo_batch.py", "attack/compare_attacks.py",
                   "evaluation/aggregate_recovery.py", "evaluation/evaluate_anomalies.py", "models/yolov8n.pt",
                   "run_final_validation.py", "validate_submission.py"]
    if archived_layout or software_package:
        py_required.remove("models/yolov8n.pt")
        py_required += ["README.md", "evaluation/audit_submission_images.py"]
    miss = [f for f in py_required if not (repo / "python_code" / f).is_file()]
    rep.add("python_code/ contains the Python implementation" + (" (model downloaded at setup)" if archived_layout or software_package else " and model"),
            "PASS" if not miss else "FAIL", ", ".join(miss))
    if archived_layout or software_package:
        setup_paths = [repo / "java_code/scripts/SETUP_WINDOWS.ps1", repo / "java_code/scripts/setup_unix.sh"]
        downloads = all(p.is_file() and "YOLO('yolov8n.pt')" in p.read_text(encoding="utf-8")
                        for p in setup_paths)
        rep.add("setup scripts obtain the pretrained model", "PASS" if downloads else "FAIL",
                "Source inspection; successful network installation requires execution")
        rep.add("archived export manifest present", "PASS" if archived_layout else "FAIL")
    # ---- deliverables
    if not software_package:
        report = repo / "report.pdf"
        if report.is_file():
            rep.add("report.pdf", "PASS" if report.read_bytes()[:5] == b"%PDF-" else "FAIL", "PDF signature checked")
        else:
            rep.add("report.pdf", missing_deliverable, "added by the student before submission")
        video = repo / "45sec_video.mp4"
        if video.is_file():
            head = video.read_bytes()[:16]
            rep.add("45sec_video.mp4", "PASS" if b"ftyp" in head else "FAIL", "MP4 'ftyp' box checked; duration NOT VERIFIED")
        else:
            rep.add("45sec_video.mp4", missing_deliverable, "added by the student before submission")
    # ---- images
    images = repo / "images"
    files = sorted(p for p in images.iterdir() if p.name not in IGNORED) if images.is_dir() else []
    if not files:
        rep.add("images/ contains submission images", missing_deliverable,
                "empty: export verified experiments with the GUI or MDIPImageExporter")
        return rep
    live = provenance(db_path)
    archive = {}
    if archived_layout:
        try:
            archive = archived_provenance(archive_path)
        except (OSError, ValueError, KeyError, csv.Error) as exc:
            rep.add("archived export manifest contents", "FAIL", str(exc))
    if software_package and not archive:
        rep.add("archived export manifest contains records", "FAIL", "No historical records available")
    # On a fresh clone, historical export records exist only in the committed manifest.
    # Prefer live provenance when available; never treat an archive as a new detector run.
    prov = dict(archive)
    if live is not None:
        prov.update(live)
    if not archive and live is None:
        prov = None
    kinds = defaultdict(int)
    by_hash = defaultdict(list)
    for f in files:
        if f.is_dir():
            rep.add(f"images/{f.name}", "FAIL", "sub-folders are not allowed")
            continue
        kind, m = classify(f.name)
        if not kind:
            rep.add(f"images/{f.name}", "FAIL", "does not follow any of the three required name formats")
            continue
        kinds[kind] += 1
        ok, why = png_ok(f)
        if not ok:
            rep.add(f"images/{f.name}", "FAIL", why)
            continue
        digest = hashlib.sha256(f.read_bytes()).hexdigest()
        by_hash[digest].append(f.name)
        problems = []
        confs = [float(x) for x in m.groups() if re.fullmatch(CONF, x or "")]
        if any(not 0 <= c <= 1 for c in confs):
            problems.append("confidence outside [0,1]")
        g = m.groups()
        if kind == "ATTACKED" and g[0] == g[2]:
            problems.append("actual result equals the original object: not a successful attack")
        if kind == "REPAIRED" and g[0] != g[2]:
            problems.append("repaired object differs from the original: not a verified recovery")
        if prov is None:
            rep.add(f"images/{f.name}", "NOT VERIFIED" if not problems else "FAIL",
                    "; ".join(problems) or "no database to check provenance")
            continue
        rec = prov.get(f.name)
        if rec is None:
            problems.append("no export provenance (not produced by MDIPImageExporter or not selected)")
        else:
            if rec["sha256"] != digest:
                problems.append("file content differs from the exported image (modified after export?)")
            if rec["kind"] != kind:
                problems.append(f"recorded as {rec['kind']}")
            expected_original = g[0]
            expected_result = g[2] if kind in ("ATTACKED", "REPAIRED") else g[0]
            for field, expected in (("original", expected_original), ("result", expected_result)):
                value = rec.get(field)
                if value and re.sub(r"[^a-z0-9]+", "-", value.lower()).strip("-") != expected:
                    problems.append(f"{field} label differs from recorded execution")
            fc = float(m.group(4) if kind == "ATTACKED" else m.group(4) if kind == "REPAIRED" else m.group(2))
            if rec["confidence"] is not None and abs(fc - rec["confidence"]) > 0.005 + 1e-9:
                problems.append(f"file-name confidence {fc} differs from stored {rec['confidence']:.4f}")
            if kind == "ATTACKED" and (rec["model"] != g[4] or rec["algorithm"] != g[5]):
                problems.append("model/algorithm differ from the recorded execution")
            if kind == "REPAIRED" and rec["algorithm"] != g[4]:
                problems.append("repair algorithm differs from the recorded filter")
        origin = "live database" if live is not None and f.name in live else "archived export manifest"
        rep.add(f"images/{f.name}", "FAIL" if problems else "PASS",
                "; ".join(problems) or f"{kind}, PNG, SHA-256/provenance OK ({origin})")
    if archived_layout:
        absent = sorted(set(archive) - {f.name for f in files})
        rep.add("all archived submission files present", "FAIL" if absent else "PASS", ", ".join(absent))
    dups = [names for names in by_hash.values() if len(names) > 1]
    rep.add("no duplicate image content under different names", "FAIL" if dups else "PASS",
            "; ".join(" = ".join(d) for d in dups))
    rep.add("submission covers original, attacked and repaired images",
            "PASS" if all(kinds[k] for k in ("ORIGINAL", "ATTACKED", "REPAIRED")) else missing_deliverable,
            ", ".join(f"{k.lower()}={kinds[k]}" for k in ("ORIGINAL", "ATTACKED", "REPAIRED")))
    return rep


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--mode", choices=("development", "final", "software-package"), default="development")
    ap.add_argument("--repo", type=Path, default=REPO)
    ap.add_argument("--db", type=Path)
    ap.add_argument("--summary", type=Path)
    a = ap.parse_args()
    repo = a.repo.resolve()
    rep = validate(repo, a.mode, (a.db or repo / "java_code/database/mdip.sqlite").resolve())
    counts = rep.counts()
    fail = counts.get("FAIL", 0)
    pending = counts.get("PENDING", 0) + counts.get("NOT VERIFIED", 0)
    code = 1 if fail else (2 if a.mode in ("final", "software-package") and pending else 0)
    overall = "FAIL" if fail else ("PENDING" if pending else "PASS")
    summary = {"tool": "validate_submission", "mode": a.mode, "generated_utc": datetime.now(timezone.utc).isoformat(),
               "overall": overall, "counts": counts, "exit_code": code, "items": rep.items}
    out = a.summary or repo / "python_code/results/validation/submission_validation.json"
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(summary, indent=2), encoding="utf-8")
    print(f"\nOVERALL: {overall}  {counts}  -> {out}")
    sys.exit(code)


if __name__ == "__main__":
    main()
