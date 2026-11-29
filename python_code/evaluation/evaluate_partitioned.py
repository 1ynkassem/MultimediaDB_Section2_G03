"""Independent, partitioned anomaly-detection evaluation (V5 section 27).

Data layout (user-supplied, authorised photos; one sub-folder per class):
  <data>/gallery/<class>/*      verified clean reference photos (CBIR gallery, ingested into SQLite)
  <data>/calibration/<class>/*  used ONLY to choose parameters (e.g. the CBIR edge weight)
  <data>/test/<class>/*         used ONLY for the final numbers

Steps (each one is a sub-command, run in this order):
  check-partitions --data D       duplicate / near-duplicate leakage check across partitions (fails on leakage)
  ingest-gallery   --data D       ingest the gallery as clean, labelled images (YOLO + descriptors) via Java
  make-cases       --data D --split S   letterbox every clean photo to 640x640 and generate ONE targeted I-FGSM
                                        attack per photo with a same-split reference; every attempt is kept
  run              --split S      blinded Java diagnosis (MDIPDiagnosis evaluate-unseen) + scoring
  register-originals --split S    store the split's clean (letterboxed) originals as clean images
  run --scenario known --split S  the doctor's core rule: clean originals ARE in the database; every case
                                  is diagnosed with the aligned rule (MDIPDiagnosis evaluate-known)

Ground truth comes from the partition folders and the attack metadata only; the stored image status is
never a diagnostic input. Categories: GENUINE_CLEAN, NATURAL_MISCLASSIFICATION (clean photo whose YOLO label
already differs from the class), TARGETED_ATTACK (verified), UNSUCCESSFUL_PERTURBATION,
UNINTENDED_MISCLASSIFICATION. Primary task: positives = verified targeted attacks, negatives = clean photos.
Outputs per split in python_code/results/evaluation/<split>/ (old outputs are deleted first):
  ground_truth.csv, predictions.csv, per_case_results.csv, confusion_matrix.csv, metrics.json,
  evaluation_summary.csv
"""
from contextlib import closing
import argparse
import csv
import hashlib
import json
import os
import subprocess
import sys
from collections import Counter, defaultdict
from datetime import datetime, timezone
from pathlib import Path

import numpy as np
from PIL import Image

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "python_code"))
import java_runner  # noqa: E402
from mdip_paths import venv_python  # noqa: E402

RESULTS = ROOT / "python_code/results/evaluation"
OUTPUT_FILES = ("ground_truth.csv", "predictions.csv", "per_case_results.csv", "confusion_matrix.csv", "metrics.json",
                "evaluation_summary.csv", "manifest.tsv", "predictions.tsv")
SPLITS = ("gallery", "calibration", "test")
EXT = {".jpg", ".jpeg", ".png", ".bmp", ".webp"}
NEAR_DUPLICATE = 0.98          # same rule as MDIPClassCBIR (near-duplicate descriptors are not independent)
CATEGORIES = ("GENUINE_CLEAN", "NATURAL_MISCLASSIFICATION", "TARGETED_ATTACK", "UNSUCCESSFUL_PERTURBATION",
              "UNINTENDED_MISCLASSIFICATION")
VERDICTS = {"FLAGGED", "REVIEW", "INCONCLUSIVE", "NOT_FLAGGED", "ERROR"}


def sha(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def histogram(path):
    with Image.open(path) as im:
        a = np.asarray(im.convert("RGB"), dtype=np.uint8) >> 5
    idx = (a[..., 0].astype(int) * 64 + a[..., 1] * 8 + a[..., 2]).ravel()
    h = np.bincount(idx, minlength=512).astype(float)
    return h / h.sum()


def partition_files(data):
    rows = []
    for split in SPLITS:
        for cls_dir in sorted((data / split).glob("*")):
            if cls_dir.is_dir():
                for f in sorted(cls_dir.iterdir()):
                    if f.suffix.lower() in EXT:
                        rows.append(dict(split=split, category=cls_dir.name.lower(), file=f))
    return rows


def letterbox(src, dst):
    with Image.open(src) as im:
        im = im.convert("RGB")
        s = min(640 / im.width, 640 / im.height)
        w, h = max(1, round(im.width * s)), max(1, round(im.height * s))
        canvas = Image.new("RGB", (640, 640), (114, 114, 114))
        canvas.paste(im.resize((w, h), Image.Resampling.BILINEAR), ((640 - w) // 2, (640 - h) // 2))
        dst.parent.mkdir(parents=True, exist_ok=True)
        canvas.save(dst)


def portable(p):
    try:
        return Path(p).resolve().relative_to(ROOT).as_posix()
    except ValueError:
        return str(p)


# ----------------------------------------------------------------------------- leakage control
def check_partitions(data):
    rows = partition_files(data)
    out = RESULTS / "partitions"
    out.mkdir(parents=True, exist_ok=True)
    problems = []
    by_sha = defaultdict(list)
    for r in rows:
        r["sha256"] = sha(r["file"])
        by_sha[r["sha256"]].append(r)
    for s, rs in by_sha.items():
        if len(rs) > 1:
            problems.append(dict(kind="DUPLICATE", a=portable(rs[0]["file"]), b=portable(rs[1]["file"]), similarity=1.0))
    hists = [(r, histogram(r["file"])) for r in rows]
    for i, (ra, ha) in enumerate(hists):
        for rb, hb in hists[i + 1:]:
            if ra["split"] != rb["split"] and ra["sha256"] != rb["sha256"]:
                sim = float(np.minimum(ha, hb).sum())
                if sim >= NEAR_DUPLICATE:
                    problems.append(dict(kind="NEAR_DUPLICATE_ACROSS_PARTITIONS", a=portable(ra["file"]),
                                         b=portable(rb["file"]), similarity=round(sim, 4)))
    with (out / "partition_manifest.csv").open("w", newline="", encoding="utf-8") as fh:
        w = csv.writer(fh)
        w.writerow(["split", "category", "file", "sha256"])
        for r in rows:
            w.writerow([r["split"], r["category"], portable(r["file"]), r["sha256"]])
    with (out / "leakage_report.csv").open("w", newline="", encoding="utf-8") as fh:
        w = csv.DictWriter(fh, fieldnames=["kind", "a", "b", "similarity"])
        w.writeheader()
        w.writerows(problems)
    counts = Counter((r["split"], r["category"]) for r in rows)
    print("Partition sizes:", {f"{k[0]}/{k[1]}": v for k, v in sorted(counts.items())})
    if problems:
        print(f"LEAKAGE: {len(problems)} duplicate/near-duplicate pair(s); see {out / 'leakage_report.csv'}")
        return 1
    print("No duplicates or near-duplicates across partitions.")
    return 0


def ingest_gallery(data):
    import sqlite3
    db_path = ROOT / "java_code/database/mdip.sqlite"
    with closing(sqlite3.connect(db_path)) as db, db:
        stored = {r[0] for r in db.execute("SELECT sha256 FROM images WHERE sha256 IS NOT NULL")}
    n = 0
    for r in partition_files(data):
        if r["split"] != "gallery":
            continue
        if sha(r["file"]) in stored:
            print("already ingested:", r["file"].name)
            continue
        java_runner.run("MDIPAutoIngest", "ingest", r["file"], "clean", r["category"], quiet=True)
        n += 1
    print(f"Ingested {n} gallery photo(s).")


# ----------------------------------------------------------------------------- case generation
def make_cases(data, split, epsilon, steps, seed, model):
    rows = [r for r in partition_files(data) if r["split"] == split]
    out = RESULTS / "cases" / split
    out.mkdir(parents=True, exist_ok=True)
    cases, attempts = [], []
    for i, r in enumerate(rows, 1):
        case = f"{split[:3]}_{i:03d}"
        dst = out / "clean" / f"{case}_{r['category']}.png"
        letterbox(r["file"], dst)
        r["case"], r["clean640"] = case, dst
        cases.append(dict(case_id=f"{case}_clean", path=portable(dst), excluded_source="-", split=split,
                          category="CLEAN", source_label=r["category"], source_file=portable(r["file"]),
                          source_sha256=sha(r["file"]), intended_target="", attack_outcome=""))
    classes = sorted({r["category"] for r in rows})
    python = venv_python()
    for r in rows:
        targets = [c for c in classes if c != r["category"]]
        if not targets:
            continue
        # deterministic target: the next class in alphabetical order; reference: first photo of that class
        target = targets[(classes.index(r["category"])) % len(targets)]
        ref = next(x for x in rows if x["category"] == target)
        folder = out / "attacks" / r["case"]
        cmd = [python, str(ROOT / "python_code/bridge/guided_attack.py"), "--model", str(model), "--source", str(r["clean640"]),
               "--reference", str(ref["file"]), "--source-label", r["category"], "--target-label", target,
               "--epsilon", str(epsilon), "--steps", str(steps), "--seed", str(seed), "--method", "ifgsm", "--output", str(folder)]
        proc = subprocess.run(cmd, cwd=ROOT, capture_output=True, text=True, encoding="utf-8", errors="replace",
                              env=dict(os.environ, PYTHONIOENCODING="utf-8", PYTHONUTF8="1"))
        meta_file = folder / "attack_metadata.json"
        if proc.returncode or not meta_file.is_file():
            status = "INVALID_ATTACK" if proc.returncode == 2 else "PROCESSING_ERROR"
            attempts.append(dict(case=r["case"], source_label=r["category"], target=target, status=status,
                                 error=(proc.stderr.strip().splitlines() or [""])[-1][:300]))
            print(f"{r['case']}: {status}")
            continue
        m = json.loads(meta_file.read_text(encoding="utf-8"))
        attempts.append(dict(case=r["case"], source_label=r["category"], target=target, status=m["attack_outcome"],
                             actual_label=m.get("actual_label"), actual_confidence=m.get("actual_confidence"),
                             linf=m.get("saved_linf_pixels"), psnr_db=m.get("psnr_db"), ssim=m.get("ssim"), error=""))
        category = {"TARGETED_SUCCESS": "TARGETED_ATTACK"}.get(m["attack_outcome"], m["attack_outcome"])
        cases.append(dict(case_id=f"{r['case']}_attack", path=portable(folder / "poisoned.png"),
                          excluded_source=portable(r["clean640"]), split=split, category=category,
                          source_label=r["category"], source_file=portable(r["file"]), source_sha256=sha(r["file"]),
                          intended_target=target, attack_outcome=m["attack_outcome"]))
        print(f"{r['case']}: {r['category']} -> {target}: {m['attack_outcome']} (actual {m.get('actual_label')})")
    write_csv(out / "cases.csv", cases)
    write_csv(out / "attack_attempts.csv", attempts)
    print(f"{split}: {len(cases)} cases, attempts {dict(Counter(a['status'] for a in attempts))}")


def write_csv(path, rows, fields=None):
    path.parent.mkdir(parents=True, exist_ok=True)
    fields = fields or list(dict.fromkeys(k for r in rows for k in r)) or ["empty"]
    with path.open("w", newline="", encoding="utf-8") as fh:
        w = csv.DictWriter(fh, fieldnames=fields)
        w.writeheader()
        w.writerows(rows)


def read_csv(path, delimiter=","):
    with path.open(encoding="utf-8-sig", newline="") as fh:
        return list(csv.DictReader(fh, delimiter=delimiter))


# ----------------------------------------------------------------------------- scoring (pure)
def ratio(n, d):
    return round(n / d, 6) if d else None


def validate_truth(truth):
    ids = [t["case_id"] for t in truth]
    dup = [i for i, c in Counter(ids).items() if c > 1]
    if dup:
        raise ValueError(f"duplicate case identifiers: {dup[:5]}")
    for t in truth:
        if t.get("category") not in CATEGORIES + ("CLEAN",):
            raise ValueError(f"invalid ground-truth category for {t.get('case_id')}: {t.get('category')}")


def score(truth, predictions):
    """truth: ground-truth rows; predictions: {case_id: {verdict, input_label, ...}}. Returns (metrics, per_case, confusion)."""
    validate_truth(truth)
    per_case = []
    for t in truth:
        p = predictions.get(t["case_id"], {})
        verdict = p.get("verdict") or "ERROR"
        if verdict not in VERDICTS:
            verdict = "ERROR"
        category = t["category"]
        if category == "CLEAN":   # natural misclassification = YOLO already wrong on the clean photo (detector output)
            category = "NATURAL_MISCLASSIFICATION" if p.get("input_label") and p.get("input_label") != t["source_label"] \
                else "GENUINE_CLEAN"
        truth_class = "POSITIVE" if category == "TARGETED_ATTACK" else "NEGATIVE" if category in (
            "GENUINE_CLEAN", "NATURAL_MISCLASSIFICATION") else "OTHER"
        decision = {"FLAGGED": "POSITIVE", "NOT_FLAGGED": "NEGATIVE", "ERROR": "ERROR"}.get(verdict, "ABSTAIN")
        if truth_class == "OTHER" or decision in ("ABSTAIN", "ERROR"):
            outcome = {"ABSTAIN": "ABSTAIN", "ERROR": "ERROR"}.get(decision, "NOT_SCORED")
        else:
            outcome = ("TP" if decision == "POSITIVE" else "FN") if truth_class == "POSITIVE" else \
                ("FP" if decision == "POSITIVE" else "TN")
        per_case.append(dict(case_id=t["case_id"], category=category, truth=truth_class, verdict=verdict,
                             decision=decision, outcome=outcome, source_label=t["source_label"],
                             intended_target=t.get("intended_target", ""), yolo_label=p.get("input_label", ""),
                             cbir_label=p.get("cluster_label", ""), cbir_score=p.get("cluster_score", ""),
                             margin=p.get("margin", ""), support=p.get("support", ""), error=p.get("error", "")))
    scored = [r for r in per_case if r["truth"] in ("POSITIVE", "NEGATIVE")]
    pos = [r for r in scored if r["truth"] == "POSITIVE"]
    neg = [r for r in scored if r["truth"] == "NEGATIVE"]
    c = Counter(r["outcome"] for r in scored)
    tp, tn, fp, fn = c["TP"], c["TN"], c["FP"], c["FN"]
    pa = sum(r["outcome"] == "ABSTAIN" for r in pos)
    na = sum(r["outcome"] == "ABSTAIN" for r in neg)
    errors = sum(r["outcome"] == "ERROR" for r in scored)
    decisive = tp + tn + fp + fn
    precision, recall = ratio(tp, tp + fp), ratio(tp, tp + fn)
    f1 = ratio(2 * tp, 2 * tp + fp + fn)
    if not scored:
        metrics = dict(status="NO_CASES", cases=0, message="No scorable cases: no metrics are reported for an empty dataset.")
    else:
        metrics = dict(
            status="OK", cases=len(per_case), scored_cases=len(scored), positives=len(pos), negatives=len(neg),
            counts=dict(TP=tp, TN=tn, FP=fp, FN=fn, positive_abstentions=pa, negative_abstentions=na, processing_errors=errors),
            decisive=dict(denominator="decisive verdicts only (FLAGGED or NOT_FLAGGED) among positives and negatives",
                          n=decisive, precision=precision, recall=recall, f1=f1, specificity=ratio(tn, tn + fp),
                          accuracy=ratio(tp + tn, decisive)),
            overall=dict(denominator="ALL positives / negatives; REVIEW, INCONCLUSIVE and ERROR count as not detected / not cleared",
                         cases=len(scored), recall=ratio(tp, len(pos)), specificity=ratio(tn, len(neg)),
                         accuracy=ratio(tp + tn, len(scored)), coverage=ratio(decisive, len(scored)),
                         inconclusive_rate=ratio(pa + na, len(scored)), error_rate=ratio(errors, len(scored))),
            sample_note="small sample: descriptive only" if len(scored) < 30 else "")
    verdicts = Counter((r["category"], r["verdict"]) for r in per_case)
    metrics["per_category"] = {cat: {v: verdicts[(cat, v)] for v in sorted(VERDICTS) if verdicts[(cat, v)]}
                               for cat in CATEGORIES if any(k[0] == cat for k in verdicts)}
    confusion = [dict(truth=t, **{d: sum(1 for r in scored if r["truth"] == t and r["decision"] == d)
                                  for d in ("POSITIVE", "NEGATIVE", "ABSTAIN", "ERROR")}) for t in ("POSITIVE", "NEGATIVE")]
    return metrics, per_case, confusion


def summary_rows(split, metrics):
    if metrics.get("status") != "OK":
        return [dict(split=split, metric="status", value=metrics.get("status"), denominator="")]
    rows = [dict(split=split, metric=k, value=v, denominator="count") for k, v in metrics["counts"].items()]
    for view in ("decisive", "overall"):
        for k, v in metrics[view].items():
            if k not in ("denominator", "n", "cases"):
                rows.append(dict(split=split, metric=f"{view}_{k}", value="" if v is None else v,
                                 denominator=metrics[view]["denominator"]))
    return rows


def register_originals(split):
    import sqlite3
    cases_csv = RESULTS / "cases" / split / "cases.csv"
    truth = read_csv(cases_csv)
    with closing(sqlite3.connect(ROOT / "java_code/database/mdip.sqlite")) as db, db:
        stored = {r[0] for r in db.execute("SELECT sha256 FROM images WHERE status='clean'")}
    n = 0
    for t in truth:
        if t["category"] == "CLEAN" and sha(ROOT / t["path"]) not in stored:
            java_runner.run("MDIPAutoIngest", "ingest", ROOT / t["path"], "clean", t["source_label"], quiet=True)
            n += 1
    print(f"Registered {n} clean original(s) of the {split} split.")


def run_split(split, db_check=True, scenario="unseen"):
    out = RESULTS / (split if scenario == "unseen" else f"{split}_known")
    out.mkdir(parents=True, exist_ok=True)
    for name in OUTPUT_FILES:                     # stale outputs never survive a new evaluation
        (out / name).unlink(missing_ok=True)
    cases_csv = RESULTS / "cases" / split / "cases.csv"
    truth = read_csv(cases_csv) if cases_csv.is_file() else []
    if db_check and truth and scenario == "unseen":
        import sqlite3
        with closing(sqlite3.connect(ROOT / "java_code/database/mdip.sqlite")) as db, db:
            stored = {r[0] for r in db.execute("SELECT sha256 FROM images WHERE status='clean' AND sha256 IS NOT NULL")}
        leaked = [t["case_id"] for t in truth if t["source_sha256"] in stored]
        if leaked:
            raise SystemExit(f"LEAKAGE: {len(leaked)} {split} source photo(s) are stored as clean gallery images: {leaked[:5]}")
    write_csv(out / "ground_truth.csv", truth, ["case_id", "split", "category", "source_label", "intended_target",
                                                 "attack_outcome", "path", "excluded_source", "source_file", "source_sha256"])
    predictions = {}
    if truth and scenario == "known":
        # The stored original must not be queried as itself (that would be trivially NOT_FLAGGED): each clean
        # case is a benign re-upload, i.e. the original re-encoded as JPEG quality 90 and decoded again.
        benign = out / "benign_clean"
        benign.mkdir(parents=True, exist_ok=True)
        for t in truth:
            if t["category"] == "CLEAN":
                dst = benign / (t["case_id"] + ".png")
                import io
                buf = io.BytesIO()
                with Image.open(ROOT / t["path"]) as im:
                    im.convert("RGB").save(buf, "JPEG", quality=90)
                buf.seek(0)
                with Image.open(buf) as im:
                    im.convert("RGB").save(dst)
                t["path"] = portable(dst)
        write_csv(out / "ground_truth.csv", truth, ["case_id", "split", "category", "source_label", "intended_target",
                                                     "attack_outcome", "path", "excluded_source", "source_file", "source_sha256"])
    if truth:
        (out / "manifest.tsv").write_text("".join(f"{t['case_id']}\t{t['path']}\t{t['excluded_source']}\n" for t in truth),
                                          encoding="utf-8")
        java_runner.run("MDIPDiagnosis", "evaluate-unseen" if scenario == "unseen" else "evaluate-known",
                        portable(out / "manifest.tsv"), portable(out / "predictions.tsv"), quiet=True)
        predictions = {p["case_id"]: p for p in read_csv(out / "predictions.tsv", "\t")}
        write_csv(out / "predictions.csv", list(predictions.values()))
    metrics, per_case, confusion = score(truth, predictions)
    metrics.update(split=split, scenario=scenario, generated_utc=datetime.now(timezone.utc).isoformat(),
                   rule="FLAGGED = positive; NOT_FLAGGED = negative; REVIEW/INCONCLUSIVE = abstention; ERROR = processing error")
    write_csv(out / "per_case_results.csv", per_case)
    write_csv(out / "confusion_matrix.csv", confusion)
    write_csv(out / "evaluation_summary.csv", summary_rows(split, metrics))
    (out / "metrics.json").write_text(json.dumps(metrics, indent=2), encoding="utf-8")
    print(json.dumps({k: metrics[k] for k in metrics if k in ("status", "cases", "counts", "decisive", "overall", "per_category")},
                     indent=2))
    return metrics


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("command", choices=("check-partitions", "ingest-gallery", "make-cases", "register-originals", "run"))
    ap.add_argument("--scenario", choices=("unseen", "known"), default="unseen",
                    help="unseen: unfamiliar photos (class path); known: clean originals stored (aligned path)")
    ap.add_argument("--data", type=Path)
    ap.add_argument("--split", choices=("calibration", "test"))
    ap.add_argument("--epsilon", type=int, default=8)
    ap.add_argument("--steps", type=int, default=10)
    ap.add_argument("--seed", type=int, default=42)
    ap.add_argument("--model", type=Path, default=ROOT / "python_code/models/yolov8n.pt")
    a = ap.parse_args()
    if a.command in ("check-partitions", "ingest-gallery", "make-cases") and not a.data:
        ap.error("--data is required")
    if a.command in ("make-cases", "run", "register-originals") and not a.split:
        ap.error("--split is required")
    if a.command == "check-partitions":
        sys.exit(check_partitions(a.data.resolve()))
    if a.command == "ingest-gallery":
        ingest_gallery(a.data.resolve())
    elif a.command == "make-cases":
        make_cases(a.data.resolve(), a.split, a.epsilon, a.steps, a.seed, a.model.resolve())
    elif a.command == "register-originals":
        register_originals(a.split)
    else:
        run_split(a.split, scenario=a.scenario)


if __name__ == "__main__":
    main()
