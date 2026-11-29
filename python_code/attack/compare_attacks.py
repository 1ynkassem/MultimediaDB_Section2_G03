"""Compare the targeted random-noise baseline with targeted I-FGSM under identical conditions.

Both methods get the same 640x640 letterboxed source, the same letterboxed reference, target
class, detector (python_code/models/yolov8n.pt), epsilon, iteration budget, seed and the same
region-based outcome rule (MDIPRegionEvidence / guided_attack.outcome).

  python python_code/attack/compare_attacks.py --source dog.jpg --reference cat.jpg \
      --source-label dog --target-label cat [--register]

Outputs (default python_code/results/attack/comparison/<source>_to_<target>_<utc>/):
  clean.png, <method>/poisoned.png, <method>/difference_x10.png, <method>/attack_metadata.json,
  results_table.csv, comparison_summary.txt, attack_comparison_grid.png
Every attempt (also failed or rejected ones) is a row in results_table.csv; with --register the
rows are stored in SQLite table attack_attempts (origin='compare_attacks').
Only authorised images and the locally controlled model may be used.
"""
from contextlib import closing
import argparse
import csv
import hashlib
import json
import sqlite3
import os
import subprocess
import sys
import time
import uuid
from datetime import datetime, timezone
from pathlib import Path

from PIL import Image, ImageDraw

ROOT = Path(__file__).resolve().parents[2]
METHODS = ("targeted-noise", "ifgsm")
FIELDS = ("comparison_id", "method", "status", "source_label", "source_confidence_before", "target_label",
          "target_confidence_after", "source_confidence_after", "actual_label", "actual_confidence", "attack_outcome",
          "epsilon_pixels", "saved_linf_pixels", "psnr_db", "ssim", "success", "seed", "steps",
          "runtime_ms", "wall_time_ms", "model_sha256", "output_dir", "error")

# Same columns as MDIPGuidedAttack.ATTEMPT_DDL (Java owns the schema; test_attack_attempts checks equality).
ATTEMPT_DDL = """
CREATE TABLE IF NOT EXISTS attack_attempts (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    created_utc TEXT NOT NULL,
    finished_utc TEXT,
    origin TEXT NOT NULL DEFAULT 'orchestrator',
    attack_method TEXT NOT NULL,
    status TEXT NOT NULL CHECK (status IN ('RUNNING','TARGETED_SUCCESS','UNINTENDED_MISCLASSIFICATION',
        'UNSUCCESSFUL_PERTURBATION','INVALID_ATTACK','PROCESSING_ERROR')),
    source_image_id INTEGER REFERENCES images(id) ON DELETE SET NULL,
    target_reference_id INTEGER REFERENCES images(id) ON DELETE SET NULL,
    source_path TEXT,
    source_sha256 TEXT,
    reference_sha256 TEXT,
    source_label TEXT,
    target_label TEXT,
    epsilon_pixels INTEGER,
    steps INTEGER,
    seed INTEGER,
    model_path TEXT,
    model_sha256 TEXT,
    poisoned_image_id INTEGER REFERENCES images(id) ON DELETE SET NULL,
    guided_run_id INTEGER,
    comparison_id TEXT,
    actual_label TEXT,
    actual_confidence REAL,
    target_confidence REAL,
    source_confidence REAL,
    source_confidence_before REAL,
    saved_linf_pixels INTEGER,
    psnr_db REAL,
    ssim REAL,
    runtime_ms INTEGER,
    output_dir TEXT,
    error TEXT
)
"""


def sha256(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def portable(path):
    try:
        return Path(path).resolve().relative_to(ROOT).as_posix()
    except ValueError:
        return str(path)


def letterbox_to(src, dst):
    """Same 640x640 letterbox (grey 114, bilinear) as the GUI's prepare640(): no aspect distortion."""
    with Image.open(src) as im:
        im = im.convert("RGB")
        s = min(640 / im.width, 640 / im.height)
        w, h = max(1, round(im.width * s)), max(1, round(im.height * s))
        canvas = Image.new("RGB", (640, 640), (114, 114, 114))
        canvas.paste(im.resize((w, h), Image.Resampling.BILINEAR), ((640 - w) // 2, (640 - h) // 2))
        canvas.save(dst)


def run_method(method, source, a, out, comparison_id, python):
    folder = out / method
    cmd = [python, str(ROOT / "python_code/bridge/guided_attack.py"), "--model", str(a.model.resolve()),
           "--source", str(source), "--reference", str(a.reference.resolve()), "--source-label", a.source_label,
           "--target-label", a.target_label, "--epsilon", str(a.epsilon), "--steps", str(a.steps),
           "--seed", str(a.seed), "--method", method, "--output", str(folder)]
    started = time.perf_counter()
    proc = subprocess.run(cmd, cwd=ROOT, capture_output=True, text=True, encoding="utf-8", errors="replace",
                              env=dict(os.environ, PYTHONIOENCODING="utf-8", PYTHONUTF8="1"))
    wall = round((time.perf_counter() - started) * 1000.0, 1)
    (out / f"{method}_log.txt").write_text(proc.stdout + proc.stderr, encoding="utf-8")
    row = dict.fromkeys(FIELDS, "")
    row.update(comparison_id=comparison_id, method=method, source_label=a.source_label.lower(),
               target_label=a.target_label.lower(), epsilon_pixels=a.epsilon, seed=a.seed, steps=a.steps,
               wall_time_ms=wall, output_dir=portable(folder))
    meta = folder / "attack_metadata.json"
    if proc.returncode != 0 or not meta.is_file():
        row["status"] = "INVALID_ATTACK" if proc.returncode == 2 else "PROCESSING_ERROR"
        row["attack_outcome"] = row["status"]
        row["success"] = False
        row["error"] = (proc.stderr.strip().splitlines() or [f"exit {proc.returncode}"])[-1][:500]
        return row, None
    m = json.loads(meta.read_text(encoding="utf-8"))
    for k in FIELDS:
        if k in m and k not in ("comparison_id", "output_dir"):
            row[k] = m[k]
    row["psnr_db"] = "inf" if m.get("psnr_is_infinite") else m.get("psnr_db")
    row["status"] = m["attack_outcome"]
    return row, m


def register(db_path, rows, a, source_path):
    db_path = Path(db_path)
    if not db_path.is_file():
        raise SystemExit(f"--register: database not found: {db_path} (initialise it with MDIPDatabase init)")
    with closing(sqlite3.connect(db_path)) as db, db:
        db.execute("PRAGMA foreign_keys=ON")
        db.execute(ATTEMPT_DDL)
        now = datetime.now(timezone.utc).isoformat()
        for r in rows:
            psnr = None if r["psnr_db"] in ("", None, "inf") else float(r["psnr_db"])
            db.execute("""INSERT INTO attack_attempts(created_utc, finished_utc, origin, attack_method, status, source_path,
                source_sha256, reference_sha256, source_label, target_label, epsilon_pixels, steps, seed, model_path,
                model_sha256, comparison_id, actual_label, actual_confidence, target_confidence, source_confidence,
                source_confidence_before, saved_linf_pixels, psnr_db, ssim, runtime_ms, output_dir, error)
                VALUES(?,?,'compare_attacks',?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                       (now, now, r["method"], r["status"], portable(source_path), sha256(source_path),
                        sha256(a.reference), r["source_label"], r["target_label"], a.epsilon, a.steps, a.seed,
                        portable(a.model), r["model_sha256"] or sha256(a.model), r["comparison_id"],
                        r["actual_label"] or None, r["actual_confidence"] or None, r["target_confidence_after"] or None,
                        r["source_confidence_after"] or None, r["source_confidence_before"] or None,
                        r["saved_linf_pixels"] if r["saved_linf_pixels"] != "" else None, psnr,
                        r["ssim"] if r["ssim"] not in ("", None) else None,
                        int(float(r["runtime_ms"] or r["wall_time_ms"])), r["output_dir"], r["error"] or None))
    print(f"Registered {len(rows)} attempt(s) in {db_path} (attack_attempts, origin=compare_attacks)")


def explain(rows):
    """Measured comparison only; no method is declared better without evidence."""
    by = {r["method"]: r for r in rows}
    lines = []
    for r in rows:
        lines.append(f"{r['method']}: outcome {r['status']}; actual region label {r['actual_label'] or 'none'} "
                     f"({r['actual_confidence'] or 0}); target confidence {r['target_confidence_after'] or 0}; "
                     f"L-inf {r['saved_linf_pixels']}/255; PSNR {r['psnr_db']} dB; SSIM {r['ssim']}; "
                     f"runtime {r['runtime_ms'] or r['wall_time_ms']} ms")
    n, f = by.get("targeted-noise"), by.get("ifgsm")
    if n and f:
        ns, fs = n["status"] == "TARGETED_SUCCESS", f["status"] == "TARGETED_SUCCESS"
        if fs and not ns:
            verdict = "I-FGSM reached a verified targeted flip under the same budget; the noise baseline did not."
        elif ns and not fs:
            verdict = "The noise baseline reached a verified targeted flip; I-FGSM did not (unexpected; inspect logs)."
        elif ns and fs:
            verdict = "Both methods reached a verified targeted flip; compare target confidence and image quality."
        else:
            verdict = "Neither method reached a verified targeted flip on this pair."
        lines.append("Verdict for this pair: " + verdict + " One pair is not representative; aggregate several pairs "
                     "with run_comparison_batch.py.")
    return "\n".join(lines)


def compare(a):
    stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    comparison_id = f"cmp_{stamp}_{uuid.uuid4().hex[:6]}"
    out = (a.output or ROOT / "python_code/results/attack/comparison" /
           f"{a.source.stem}_to_{a.target_label}_{stamp}").resolve()
    out.mkdir(parents=True, exist_ok=True)
    source = out / "clean.png"
    letterbox_to(a.source, source)
    python = a.python or sys.executable
    rows, panels = [], []
    for method in METHODS:
        row, meta = run_method(method, source, a, out, comparison_id, python)
        rows.append(row)
        panels.append((method, out / method, row, meta))
    with (out / "results_table.csv").open("w", newline="", encoding="utf-8") as fh:
        w = csv.DictWriter(fh, fieldnames=FIELDS)
        w.writeheader()
        w.writerows(rows)
    (out / "comparison_summary.txt").write_text(explain(rows) + "\n", encoding="utf-8")
    grid = Image.new("RGB", (3 * 320, 2 * 365), "white")
    draw = ImageDraw.Draw(grid)
    for i, (method, folder, row, meta) in enumerate(panels):
        tiles = [(source, f"Clean: {row['source_label']} {row['source_confidence_before'] or ''}")]
        if meta:
            tiles += [(folder / "poisoned.png", f"{method}: {row['status']} | actual {row['actual_label']}"),
                      (folder / "difference_x10.png", "Absolute difference x10")]
        for j, (file, label) in enumerate(tiles):
            with Image.open(file) as im:
                grid.paste(im.resize((320, 320)), (j * 320, i * 365))
            draw.text((j * 320 + 4, i * 365 + 325), label, fill="black")
        if not meta:
            draw.text((324, i * 365 + 150), f"{method}: {row['status']} - {row['error'][:60]}", fill="red")
    grid.save(out / "attack_comparison_grid.png")
    if a.register:
        register(a.db, rows, a, source)
    print(out / "results_table.csv")
    print(explain(rows))
    return out, rows


def parser():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--source", type=Path, required=True)
    p.add_argument("--reference", type=Path, required=True)
    p.add_argument("--source-label", required=True)
    p.add_argument("--target-label", required=True)
    p.add_argument("--model", type=Path, default=ROOT / "python_code/models/yolov8n.pt")
    p.add_argument("--epsilon", type=int, default=8)
    p.add_argument("--steps", type=int, default=10)
    p.add_argument("--seed", type=int, default=42)
    p.add_argument("--output", type=Path)
    p.add_argument("--python", help="interpreter with torch/ultralytics (default: this one)")
    p.add_argument("--register", action="store_true", help="store every attempt in SQLite attack_attempts")
    p.add_argument("--db", type=Path, default=ROOT / "java_code/database/mdip.sqlite")
    return p


def main():
    compare(parser().parse_args())


if __name__ == "__main__":
    main()
