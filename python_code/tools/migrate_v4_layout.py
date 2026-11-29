"""Migrate a v4 project (java/, data/, results/) into the V5 GitHub layout (java_code/, python_code/).

  python python_code/tools/migrate_v4_layout.py --old /path/to/v4/projectmultimedia [--copy-results]

1. Makes a consistent SQLite backup of the current V5 database (if one exists).
2. Copies <old>/data/mdip.sqlite to java_code/database/mdip.sqlite and the stored image folders
   (<old>/data/<folder>/) to java_code/database/<folder>/ (originals are never modified).
3. Rewrites stored relative paths in every TEXT column:
     data/...         -> java_code/database/...
     results/java/... -> java_code/results/...
     results/...      -> python_code/results/...
     yolov8n.pt, attack/yolov8n.pt, attack/attack/yolov8n.pt -> python_code/models/yolov8n.pt
4. Runs nothing else: start the application (or `MDIPDatabase init`) once to add the V5 tables and
   columns (backward-compatible migrations) and `MDIPDescriptorStore sync` for descriptor v2.
Idempotent: already migrated values are left unchanged.
"""
from __future__ import annotations
import sys as _sys
from pathlib import Path as _P
_sys.path.insert(0, str(_P(__file__).resolve().parents[1]))
from mdip_paths import find_repo  # noqa: E402

import argparse
import shutil
import sqlite3
from contextlib import closing
from datetime import datetime, timezone
from pathlib import Path

PREFIXES = (("data/", "java_code/database/"), ("results/java/", "java_code/results/"), ("results/", "python_code/results/"))
MODELS = {"yolov8n.pt", "attack/yolov8n.pt", "attack/attack/yolov8n.pt", "detection/yolov8n.pt"}


def rewrite(value):
    if not isinstance(value, str):
        return value
    v = value.replace("\\", "/")
    if v in MODELS:
        return "python_code/models/yolov8n.pt"
    for old, new in PREFIXES:
        if v.startswith(old):
            return new + v[len(old):]
    return value


def rewrite_database(db_path):
    changed = 0
    with closing(sqlite3.connect(db_path)) as db:
        tables = [r[0] for r in db.execute("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'")]
        for t in tables:
            cols = [r[1] for r in db.execute(f'PRAGMA table_info("{t}")') if (r[2] or "").upper() in ("TEXT", "")]
            for c in cols:
                rows = db.execute(f'SELECT rowid, "{c}" FROM "{t}" WHERE typeof("{c}")=\'text\'').fetchall()
                for rowid, value in rows:
                    new = rewrite(value)
                    if new != value:
                        db.execute(f'UPDATE "{t}" SET "{c}"=? WHERE rowid=?', (new, rowid))
                        changed += 1
        db.commit()
        ok = db.execute("PRAGMA integrity_check").fetchone()[0]
    return changed, ok


def backup(db_path):
    if not db_path.is_file():
        return None
    dst = db_path.with_name("mdip.before_v5_layout_" + datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ") + ".sqlite")
    with closing(sqlite3.connect(db_path.resolve().as_uri() + "?mode=ro", uri=True)) as src, closing(sqlite3.connect(dst)) as out:
        src.backup(out)
    return dst


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--old", type=Path, help="v4 project root (contains java/pom.xml and data/)")
    ap.add_argument("--repo", type=Path, default=find_repo())
    ap.add_argument("--copy-results", action="store_true", help="also copy <old>/results into the new layout")
    a = ap.parse_args()
    repo = a.repo.resolve()
    target = repo / "java_code/database/mdip.sqlite"
    saved = backup(target)
    if saved:
        print("Backup of the current database:", saved)
    if a.old:
        old = a.old.resolve()
        if not (old / "data/mdip.sqlite").is_file():
            raise SystemExit(f"{old} is not a v4 project (data/mdip.sqlite missing)")
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(old / "data/mdip.sqlite", target)
        for folder in sorted(p for p in (old / "data").iterdir() if p.is_dir()):
            shutil.copytree(folder, target.parent / folder.name, dirs_exist_ok=True)
        if a.copy_results and (old / "results").is_dir():
            if (old / "results/java").is_dir():
                shutil.copytree(old / "results/java", repo / "java_code/results", dirs_exist_ok=True)
            for p in (old / "results").iterdir():
                if p.name != "java":
                    dst = repo / "python_code/results" / p.name
                    shutil.copytree(p, dst, dirs_exist_ok=True) if p.is_dir() else shutil.copy2(p, dst)
    if not target.is_file():
        raise SystemExit(f"No database at {target}")
    changed, ok = rewrite_database(target)
    print(f"Rewrote {changed} stored path value(s); integrity_check={ok}")
    print("Next: start the GUI once (or run MDIPDatabase init), then MDIPDescriptorStore sync.")


if __name__ == "__main__":
    main()
