"""Run compare_attacks.py on several (source, reference) pairs and aggregate the measured results.

pairs CSV columns: source,reference,source_label,target_label
  python python_code/attack/run_comparison_batch.py --pairs pairs.csv [--register] [--epsilon 8 --steps 10]

Writes <out>/all_attempts.csv (every attempt, failures included) and <out>/method_summary.csv
(per method: attempts, outcome counts, verified-success rate, mean L-inf/PSNR/SSIM/runtime over
completed attempts) plus method_summary.txt. Nothing is filtered for favourable results.
"""
import argparse
import csv
import statistics
import sys
from collections import Counter, defaultdict
from datetime import datetime, timezone
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import compare_attacks  # noqa: E402

ROOT = compare_attacks.ROOT
OUTCOMES = ("TARGETED_SUCCESS", "UNINTENDED_MISCLASSIFICATION", "UNSUCCESSFUL_PERTURBATION", "INVALID_ATTACK",
            "PROCESSING_ERROR")


def mean(values):
    vals = [float(v) for v in values if v not in ("", None, "inf")]
    return round(statistics.mean(vals), 4) if vals else ""


def summarise(rows):
    by = defaultdict(list)
    for r in rows:
        by[r["method"]].append(r)
    summary = []
    for method, rs in sorted(by.items()):
        c = Counter(r["status"] for r in rs)
        done = [r for r in rs if r["status"] not in ("INVALID_ATTACK", "PROCESSING_ERROR")]
        summary.append(dict(method=method, attempts=len(rs), completed=len(done),
                            **{o.lower(): c.get(o, 0) for o in OUTCOMES},
                            verified_success_rate_completed=round(c.get("TARGETED_SUCCESS", 0) / len(done), 4) if done else "",
                            mean_target_confidence=mean(r["target_confidence_after"] for r in done),
                            mean_linf=mean(r["saved_linf_pixels"] for r in done), mean_psnr_db=mean(r["psnr_db"] for r in done),
                            mean_ssim=mean(r["ssim"] for r in done), mean_runtime_ms=mean(r["runtime_ms"] for r in done)))
    return summary


def main():
    p = compare_attacks.parser()
    for action in list(p._actions):
        if action.dest in ("source", "reference", "source_label", "target_label"):
            action.required = False
    p.add_argument("--pairs", type=Path, required=True)
    p.add_argument("--batch-output", type=Path)
    a = p.parse_args()
    stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    out = (a.batch_output or ROOT / "python_code/results/attack/comparison_batch" / stamp).resolve()
    out.mkdir(parents=True, exist_ok=True)
    rows = []
    with a.pairs.open(encoding="utf-8-sig", newline="") as fh:
        pairs = list(csv.DictReader(fh))
    for i, pair in enumerate(pairs, 1):
        args = argparse.Namespace(**vars(a))
        args.source, args.reference = Path(pair["source"]), Path(pair["reference"])
        args.source_label, args.target_label = pair["source_label"], pair["target_label"]
        args.output = out / f"pair_{i:02d}_{args.source.stem}_to_{args.target_label}"
        print(f"=== pair {i}/{len(pairs)}: {args.source.name} ({args.source_label}) -> {args.target_label}")
        try:
            _, pair_rows = compare_attacks.compare(args)
        except Exception as error:          # keep going; the failure is part of the record
            pair_rows = [dict(dict.fromkeys(compare_attacks.FIELDS, ""), method=m, status="PROCESSING_ERROR",
                              source_label=args.source_label, target_label=args.target_label, error=str(error)[:300])
                         for m in compare_attacks.METHODS]
        for r in pair_rows:
            r["pair"] = i
            r["source_file"] = args.source.name
        rows += pair_rows
    fields = ["pair", "source_file"] + list(compare_attacks.FIELDS)
    with (out / "all_attempts.csv").open("w", newline="", encoding="utf-8") as fh:
        w = csv.DictWriter(fh, fieldnames=fields)
        w.writeheader()
        w.writerows(rows)
    summary = summarise(rows)
    with (out / "method_summary.csv").open("w", newline="", encoding="utf-8") as fh:
        w = csv.DictWriter(fh, fieldnames=list(summary[0]))
        w.writeheader()
        w.writerows(summary)
    text = [f"{len(pairs)} pair(s), {len(rows)} attempt(s). Rates use completed attempts as denominator."]
    for s in summary:
        text.append(f"{s['method']}: {s['targeted_success']}/{s['completed']} verified targeted successes, "
                    f"{s['unintended_misclassification']} unintended, {s['unsuccessful_perturbation']} unsuccessful, "
                    f"{s['invalid_attack']} invalid, {s['processing_error']} errors; mean PSNR {s['mean_psnr_db']} dB, "
                    f"SSIM {s['mean_ssim']}, L-inf {s['mean_linf']}, runtime {s['mean_runtime_ms']} ms")
    (out / "method_summary.txt").write_text("\n".join(text) + "\n", encoding="utf-8")
    print("\n".join(text))


if __name__ == "__main__":
    main()
